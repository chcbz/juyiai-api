package cn.jia.chat.service;

import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.agent.team.*;
import cn.jia.chat.config.TeamChatSchemaInitializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiFunction;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real owner binding and message/link SQL. Only CORE callbacks are simulated. */
class TeamChatMySqlTest extends SkillManagementMySqlFixture {
    private static final String SHA="b".repeat(64);
    private static final TeamScope S=new TeamScope("tenant","client","Alice","task");
    private static final TeamState.Executor LEAD=new TeamState.Executor("tenant","client","provider","external",7);
    private static final TeamAccess.Delivery D=new TeamAccess.Delivery("d","1",SHA);
    private static final Map<String,String> RESULTS=Map.of("shots","a","social","b");
    private static final String KEY="test-message-key";

    private static String sql(String path,String table) throws Exception {
        Path file=Path.of(path);
        if (!Files.exists(file)) file=Path.of("chat/jia-chat-service").resolve(path);
        if (!Files.exists(file)) file=Path.of("../../chat/jia-chat-service").resolve(path);
        var schema=Files.readString(file);
        int start=schema.indexOf("CREATE TABLE "+table+" (");
        return schema.substring(start,schema.indexOf(';',start));
    }
    @Test void ownerOnlyRevisionsAndSubmissionEvidence() throws Exception {
        String name="chat_"+Long.toUnsignedString(System.nanoTime(),36);
        admin.execute("CREATE DATABASE `"+name+"` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var ds=source(name); var jdbc=new JdbcTemplate(ds);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        for (String table:List.of("chat_conversation","chat_message"))
            jdbc.execute(sql("src/mmdRegressionTest/resources/contracts/revision-chat-tables.sql",table));
        jdbc.execute(sql("../jia-chat-mapper/src/main/resources/db/chat-deliberation-schema.sql","IF NOT EXISTS chat_bounty_binding"));
        new TeamChatSchemaInitializer(jdbc).afterPropertiesSet();
        var access=mock(TeamAccess.class); var factory=new StaticListableBeanFactory(); factory.addBean("access",access);
        var chat=new TeamChatService(jdbc,factory.getBeanProvider(TeamAccess.class));
        var lead=new TeamPlan.Participant("copy","LEAD",LEAD.agentId());
        var plan=new TeamPlan("plan-1","campaign:1",2,List.of(lead),List.of(),List.of(
                new TeamPlan.Node("merge","copy","FINAL",List.of(),List.of(),List.of("shots","social"))));
        var target=new TeamState.Target("copy",LEAD,1,"cap",SHA,"lead",false);
        var frozen=new TeamState.Frozen("p",SHA,plan,"MANUAL","v1","payer",1,1,SHA,SHA,SHA,SHA,Map.of(),List.of(target),List.of(),null,"");
        var run=new TeamState.Run("p",1,1,"g",1,2,3,true,true,false,0,1,"h",1,SHA,"HELD","",1);
        var current=new TeamState.Current(S,run,frozen,List.of(new TeamState.NodeRef("shots","w","1",0)));
        var task=new AgentTaskMetaEntity(); task.setRewardStatus("reviewing");
        doAnswer(call->{
            BiFunction<AgentTaskMetaEntity,TeamState.Current,Object> fn=call.getArgument(1);
            return tx.execute(t->fn.apply(task,current));
        }).when(access).locked(eq(S),any());
        when(access.delivery(S,1)).thenReturn(Optional.of(D));
        when(access.pending(S,1)).thenReturn(Optional.of(new TeamAccess.Question("q",SHA,List.of(
                new TeamAccess.Field("field","field",List.of(new TeamAccess.Option("a","a"),new TeamAccess.Option("b","b")))),List.of("merge"))));
        String id=tx.execute(t->chat.bind(S,"p",1,"g",LEAD));
        assertEquals(id,tx.execute(t->chat.bind(S,"p",1,"g",LEAD)));
        assertEquals(S,chat.resolve("tenant","client","Alice",id));
        assertThrows(TeamPortException.class,()->chat.resolve("tenant","client","provider",id));
        tx.executeWithoutResult(t->{
            String first=chat.answer(current,"q",SHA,Map.of("field","a"));
            assertEquals(first,chat.answer(current,"q",SHA,Map.of("field","a")));
            assertThrows(TeamPortException.class,()->chat.answer(current,"q",SHA,Map.of("field","b")));
            assertThrows(TeamPortException.class,()->chat.answer(current,"q","0".repeat(64),Map.of("field","a")));
            assertFalse(chat.complete(current,D,RESULTS));
            chat.submitted(current,D,RESULTS); chat.submitted(current,D,RESULTS);
            assertTrue(chat.complete(current,D,RESULTS));
            assertFalse(chat.complete(current,D,Map.of("shots","b","social","a")));
        });
        var action=new TeamAccess.Revision("p",1,2,D,List.of("shots"),"只改分镜");
        assertThrows(TeamPortException.class,()->chat.revise(S,"other",id,KEY,action));
        when(access.revise(S,"payer",id,KEY,action)).thenReturn(new TeamAccess.RevisionReceipt("op","p",2,3));
        String interrupted="test-message-uncommitted";
        when(access.revise(S,"payer",id,interrupted,action)).thenThrow(new IllegalStateException("injected rollback"));
        assertThrows(IllegalStateException.class,()->chat.revise(S,"payer",id,interrupted,action));
        assertThrows(TeamPortException.class,()->chat.receipt(S,"payer",id,interrupted));
        var result=chat.revise(S,"payer",id,KEY,action);
        assertEquals(result,chat.receipt(S,"payer",id,KEY)); assertEquals(result,chat.revise(S,"payer",id,KEY,action));
        verify(access,times(1)).revise(S,"payer",id,KEY,action);
        assertEquals("KEY_REUSED",assertThrows(TeamPortException.class,()->chat.revise(S,"payer",id,KEY,
                new TeamAccess.Revision("p",1,2,D,List.of("shots"),"其他"))).code());
        assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM chat_message",Integer.class));
        assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE sync_status='EXCLUDED'",Integer.class));
        jdbc.update("UPDATE chat_message SET content='changed' WHERE message_type='ASSISTANT'");
        tx.executeWithoutResult(t->assertFalse(chat.complete(current,D,RESULTS)));
        jdbc.update("DELETE FROM chat_message WHERE message_type='ASSISTANT'");
        tx.executeWithoutResult(t->assertFalse(chat.complete(current,D,RESULTS)));
    }
}
