package cn.jia.chat.service;

import cn.jia.agent.entity.AgentRuntimeDTO;
import cn.jia.agent.service.AgentService;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.chat.api.ChatPrivateInboxController;
import cn.jia.core.entity.JsonRequest;
import com.github.pagehelper.PageInfo;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatPrivateInboxMySqlTest extends SkillManagementMySqlFixture {
    final ChatPrivateInbox.Scope s=new ChatPrivateInbox.Scope("0","owner","client");
    final AgentService agents=mock(AgentService.class);
    final AgentRuntimeDTO agent=new AgentRuntimeDTO();
    JdbcTemplate jdbc;
    ChatPrivateInbox inbox;
    TransactionTemplate tx;
    @BeforeEach void setup() throws Exception {
        String database="cyf_private_inbox_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE `"+database+"` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var ds=source(database);jdbc=new JdbcTemplate(ds);
        new ResourceDatabasePopulator(new ClassPathResource("contracts/revision-chat-tables.sql"),new ClassPathResource("db/user-stream-state.sql")).execute(ds);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        agent.setAgentId("agent");agent.setSystemAgent(false);agent.setBoundToMe(true);agent.setCanOperate(true);
        when(agents.listRoster(null,null,1,100)).thenReturn(PageInfo.of(List.of(agent)));
        inbox=new ChatPrivateInbox(jdbc,agents);
        for(int id:List.of(42,43))jdbc.update("INSERT INTO chat_conversation(id,jiacn,client_id,conversation_type,conversation_scope_type,conversation_scope_key,target_agent_id,target_agent_ids) VALUES(?,'owner','client','juyiting','private','agent:agent','agent',JSON_ARRAY('agent'))",id);
    }
    void add(long conversation,long message){
        tx.executeWithoutResult(t->{
            jdbc.update("INSERT INTO chat_message(id,conversation_id,jiacn,client_id,message_type,sender_type,conversation_type) VALUES(?,?,'owner','client','ASSISTANT','agent','juyiting')",message,""+conversation);
            inbox.append(s,conversation,1,"agent","req"+message,message);
        });
    }
    @Test void independentThreadsAndMonotoneReadAcrossSessions(){
        add(42,91);add(42,90);add(43,92);
        var other=new ChatPrivateInbox(jdbc,agents);
        assertEquals(2,other.snapshot(s).threads().size());
        assertEquals("1",tx.execute(t->inbox.read(s,42,1,1)).unreadCount());
        assertEquals("90",other.snapshot(s).threads().stream().filter(r->r.conversationId().equals("42")).findFirst().orElseThrow().messageId());
        assertThrows(ChatPrivateInbox.Unavailable.class,()->tx.execute(t->other.read(s,42,1,3)));
        tx.execute(t->other.read(s,42,1,2));
        assertEquals("2",tx.execute(t->inbox.read(s,42,1,1)).readSequence());
        assertEquals(List.of("43"),inbox.snapshot(s).threads().stream().map(ChatPrivateInbox.Unread::conversationId).toList());
    }
    @Test void noCrossScopeOrStaleGeneration(){
        add(42,91);
        for(var foreign:List.of(new ChatPrivateInbox.Scope("1","owner","client"),new ChatPrivateInbox.Scope("0","Owner","client"),new ChatPrivateInbox.Scope("0","owner","other"))){
            assertTrue(inbox.snapshot(foreign).threads().isEmpty());
            assertThrows(ChatPrivateInbox.Unavailable.class,()->tx.execute(t->inbox.read(foreign,42,1,1)));
        }
        for(String set:List.of("target_agent_ids=JSON_ARRAY('other')","target_agent_ids=JSON_ARRAY('agent'),lifecycle_generation=2","lifecycle_generation=1,deleted_at=123")){
            jdbc.update("UPDATE chat_conversation SET "+set+" WHERE id=42");
            assertTrue(inbox.snapshot(s).threads().isEmpty());
            assertThrows(ChatPrivateInbox.Unavailable.class,()->tx.execute(t->inbox.read(s,42,1,1)));
        }
    }
    @Test void pinsConvergeAndRevocationHidesEverything(){
        add(42,90);
        var first=tx.execute(t->inbox.pin(s,"agent",true,0));
        assertEquals("1",first.revision());assertEquals(first,tx.execute(t->inbox.pin(s,"agent",true,0)));
        assertThrows(ChatPrivateInbox.Conflict.class,()->tx.execute(t->inbox.pin(s,"agent",false,0)));
        assertEquals("2",tx.execute(t->inbox.pin(s,"agent",false,1)).revision());
        agent.setBoundToMe(false);
        assertTrue(inbox.snapshot(s).threads().isEmpty());assertTrue(inbox.snapshot(s).pins().isEmpty());
        assertThrows(ChatPrivateInbox.Unavailable.class,()->tx.execute(t->inbox.pin(s,"agent",true,2)));
        assertThrows(ChatPrivateInbox.Unavailable.class,()->tx.execute(t->inbox.read(s,42,1,1)));
    }
    @Test void rollbackAndReplayCannotInflateCounts(){
        tx.executeWithoutResult(t->{add(42,90);t.setRollbackOnly();});
        assertTrue(inbox.snapshot(s).threads().isEmpty());add(42,90);
        assertThrows(org.springframework.dao.DuplicateKeyException.class,()->tx.executeWithoutResult(t->inbox.append(s,42,1,"agent","req90",91)));
        assertEquals("1",inbox.snapshot(s).threads().getFirst().throughSequence());
    }
    @Test void genericNamespacesActorsReadersAndGenerationsStayIndependent(){
        var store=new UserStreamState(jdbc);
        var me=new UserStreamState.Reader("0","owner","client");
        var other=new UserStreamState.Reader("0","other","client");
        var team=new UserStreamState.Stream(me,"TEAM","42",1);
        var targets=new UserStreamState.TargetSet(me,"TEAM","AGENT");
        add(42,90);
        tx.executeWithoutResult(t->{
            store.append(team,"AGENT","agent","req90","90");
            store.append(team,"AGENT","second","req90","91");
            store.append(new UserStreamState.Stream(me,"TEAM","42",2),"USER","agent","req90","90");
            store.append(new UserStreamState.Stream(other,"TEAM","42",1),"USER","agent","req90","90");
            store.acknowledge(team,1);
            store.pin(targets,"agent",true,0);
        });
        assertThrows(IllegalArgumentException.class,()->tx.executeWithoutResult(t->store.acknowledge(team,3)));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM user_stream_receipt WHERE seen",Integer.class));
        assertEquals(1,store.pins(targets).size());
        assertTrue(store.pins(new UserStreamState.TargetSet(me,"TEAM","FILE")).isEmpty());
        assertTrue(store.pins(new UserStreamState.TargetSet(other,"TEAM","AGENT")).isEmpty());
        assertTrue(inbox.snapshot(s).pins().isEmpty());
        assertEquals("1",inbox.snapshot(s).threads().getFirst().unreadCount());
    }
    @Test void noClientAuthorityOrLossySequence(){
        var api=new ChatPrivateInboxController(inbox,null,null);
        for(Object value:List.of(1,"01","0","9223372036854775808"))assertThrows(ChatPrivateInboxController.Invalid.class,
                ()->api.read(new JsonRequest<>(1,"req",Map.of("conversationId","42","generation","1","throughSequence",value)),null));
        assertThrows(ChatPrivateInboxController.Invalid.class,()->api.pin(new JsonRequest<>(1,"req",Map.of("owner","other","agentId","agent","pinned",true,"expectedRevision","0")),null));
        assertThrows(ChatPrivateInbox.Unavailable.class,()->api.snapshot(null));
    }
}
