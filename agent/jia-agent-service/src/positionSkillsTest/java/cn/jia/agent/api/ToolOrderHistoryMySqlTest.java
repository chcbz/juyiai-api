package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.SkillCanonicalJson;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import static org.junit.jupiter.api.Assertions.*;

/** Local isolated MySQL; verify real receipt join, version exclusion and event timing together. */
class ToolOrderHistoryMySqlTest {
    private final Actor me=new Actor("payer","t","c","owner");
    private final String code="t_"+"a".repeat(22);
    private final Map<String,Object> pin=Map.of("title","已发布工具","revision",3,"delivery","private terms");
    private final String sha=PublishedToolOrders.digest(pin);
    private JdbcTemplate admin,db;
    private PublishedToolOrders orders;
    private String name;

    @BeforeEach void setup() throws Exception {
        String url=System.getenv("CYF_POSITION_TEST_JDBC");
        assertNotNull(url);assertTrue(url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/mysql(?:\\?.*)?"));
        String user=System.getenv("CYF_POSITION_TEST_USER"),password=System.getenv("CYF_POSITION_TEST_PASSWORD");
        admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password));
        name="toh_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE "+name+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        db=new JdbcTemplate(new DriverManagerDataSource(url.replace("/mysql","/"+name),user,password));
        for(String file:List.of("agent-quick-tool","agent-quick-tool-order","agent-task-creation-operation","agent-task-bounty-bootstrap-outbox")){
            String ddl=new ClassPathResource("db/"+file+"-v1.sql").getContentAsString(StandardCharsets.UTF_8);
            db.execute(ddl.replaceAll("(?m)^--.*$","").strip().replaceFirst(";$",""));
        }
        db.execute("""
            CREATE TABLE chat_interaction_step(task_id TEXT,tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,
                conversation_id TEXT,request_id TEXT,assignment_revision BIGINT,grant_id TEXT,step_number INT,state TEXT)
            """);
        db.execute("""
            CREATE TABLE chat_conversation_event(tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,conversation_id TEXT,
                request_id TEXT,event_type TEXT,occurred_at BIGINT,event_sequence BIGINT,payload_json JSON)
            """);
        // The publisher need not be the current payer or the owner of the order.
        db.update("INSERT INTO agent_quick_tool(code,tenant_id,client_id,owner_jiacn,revision,draft_json,published_json,changed_at) VALUES (?,'t','c','author',3,'{}',?,1)",
                code,SkillCanonicalJson.write(Map.of("operation","task","files",Map.of("index.html","ok","style.css","","main.js",""),"publication",pin)));
        orders=new PublishedToolOrders(db,null,null,null,null);
    }
    @AfterEach void cleanup(){if(name!=null && name.matches("toh_[a-f0-9]{32}"))admin.execute("DROP DATABASE "+name);}

    private void place(int n,Actor actor,String version){
        String key="%064x".formatted(n),task=""+n;
        db.update("""
            INSERT INTO agent_quick_tool_order(operation_sha,request_sha,tenant_id,client_id,owner_jiacn,payer,code,publication_sha,task_id,price_wen)
            VALUES (?,?,?,?,?,?,?,?,?,0)
            """,key,key,actor.tenantId(),actor.clientId(),actor.ownerJiacn(),actor.actorId(),code,version,task);
        db.update("""
            INSERT INTO agent_task_creation_operation(operation_id,owner_jiacn,idempotency_key,request_hash,operation_state,task_id,input_refs_json,created_at,tenant_id,client_id)
            VALUES (?,?,?,?,'COMMITTED',?,'[]',1700000000000,?,?)
            ""","atco2_%032x".formatted(n),actor.ownerJiacn(),"tool-"+key,key,task,actor.tenantId(),actor.clientId());
    }

    @Test void sameTimeOrdersRemainReachableAcrossEmptyPagesNewInsertsAndIdentityChanges(){
        place(1,me,sha);
        for(int i=2;i<=21;i++)place(i,me,i%2==0?PublishedToolOrders.draftSha(code,3,"{}"):"0".repeat(64));
        var others=List.of(new Actor("other","t","c","owner"),new Actor("payer","t","c","other"),
                new Actor("payer","t","other","owner"),new Actor("payer","other","c","owner"));
        for(int i=0;i<others.size();i++)place(22+i,others.get(i),sha);
        var first=orders.history(me,null);
        assertTrue(first.items().isEmpty());assertNotNull(first.nextCursor());
        for(var other:others)assertEquals(400,assertThrows(PositionSkillException.class,()->orders.history(other,first.nextCursor())).status());
        assertThrows(PositionSkillException.class,()->orders.history(me,"invalid"));
        place(26,me,sha);
        var second=orders.history(me,first.nextCursor());
        assertNull(second.nextCursor());assertTrue(second.serverTime()>1700000000000L);
        assertEquals(List.of(new ToolOrderHistory.Item(code,"1",sha,"已发布工具","QUEUED",1700000000000L)),second.items());
        assertEquals("26",orders.history(me,null).items().getFirst().taskId());
        db.update("UPDATE agent_quick_tool SET published_json=NULL");
        assertTrue(orders.history(me,first.nextCursor()).items().isEmpty());
    }

    private Map<String,Object> event(String task){
        var jwt=Jwt.withTokenValue("fixture").header("alg","none").subject("payer").claim("tenant_id","t").claim("client_id","c").claim("jiacn","owner").build();
        var stream=new ToolOrderActivityController(db,orders).subscribe(new JwtAuthenticationToken(jwt,List.of()),code,task,
                new MockHttpServletRequest(),new MockHttpServletResponse());
        return stream.filter(frame->frame.data()!=null).blockFirst(Duration.ofSeconds(5)).data().data();
    }
    @Test void recoveryRequiresTheSamePublicationAndCreationReceiptButMissingTimingDoesNotBreakLegacyEvents(){
        place(1,me,sha);place(2,me,PublishedToolOrders.draftSha(code,3,"{}"));
        place(3,new Actor("other","t","c","owner"),sha);
        assertThrows(PositionSkillException.class,()->event("3"));
        var data=event("1");assertEquals(true,data.get("recoverable"));assertEquals(1700000000000L,data.get("createdAt"));
        assertTrue((long)data.get("serverTime")>=1700000000000L);assertEquals("QUEUED",data.get("phase"));
        assertEquals(false,event("2").get("recoverable"));
        db.update("UPDATE agent_quick_tool SET published_json=JSON_SET(published_json,'$.schedulePersona','role')");
        assertTrue(orders.history(me,null).items().isEmpty());assertEquals(false,event("1").get("recoverable"));
        db.update("UPDATE agent_quick_tool SET published_json=JSON_SET(published_json,'$.executionModes',JSON_ARRAY('immediate','scheduled'))");
        assertEquals(true,event("1").get("recoverable"));
        db.update("UPDATE agent_task_creation_operation SET idempotency_key='different' WHERE task_id='1'");
        assertTrue(orders.history(me,null).items().isEmpty());
        var old=event("1");assertFalse(old.containsKey("createdAt"));assertEquals(false,old.get("recoverable"));
    }
}
