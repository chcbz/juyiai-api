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

    @Test void catalogCrossesOneHundredEvenWhenTimestampsTie() {
        var env=new org.apache.ibatis.mapping.Environment("catalog",new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(),db.getDataSource());
        var config=new org.apache.ibatis.session.Configuration(env);
        var type=cn.jia.agent.mapper.QuickToolMapper.class;
        config.addMapper(type);
        for(int i=0;i<103;i++)db.update("""
            INSERT INTO agent_quick_tool(code,tenant_id,client_id,owner_jiacn,revision,draft_json,published_json,changed_at,listed)
            VALUES (?,'t','c','author',1,'{}',JSON_OBJECT('title',?),?,?)
            ""","t_%022d".formatted(i),"Tool "+i,i<60?20:10,i!=50);
        try(var sql=new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(config).openSession()){
            var mapper=sql.getMapper(type);
            var first=mapper.catalogPage(Long.MAX_VALUE,"",51);
            var second=mapper.catalogPage(first.get(49).changedAt(),first.get(49).code(),51);
            var last=mapper.catalogPage(second.get(49).changedAt(),second.get(49).code(),51);
            assertEquals(51,first.size());assertEquals("Tool 51",second.get(0).title());
            assertEquals(2,last.size());assertEquals("Tool 102",last.get(1).title());
        }
    }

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
        assertEquals(List.of(new ToolOrderHistory.Item(code,"1",sha,"已发布工具","QUEUED",1700000000000L,false)),second.items());
        assertEquals("26",orders.history(me,null).items().getFirst().taskId());
        db.update("UPDATE agent_quick_tool SET published_json=NULL");
        assertTrue(orders.history(me,first.nextCursor()).items().isEmpty());
    }

    @Test void historicalFilesRequireAcceptanceAndExactAdmissionAndNeverExposeMaterials(){
        place(1,me,sha);
        db.update("UPDATE agent_quick_tool SET published_json=NULL");
        db.update("UPDATE agent_quick_tool_order SET acceptance_status='accepted',accepted_output_id='out',accepted_hash=?","b".repeat(64));
        assertTrue(orders.history(me,null).items().isEmpty());
        db.update("""
            INSERT INTO agent_task_bounty_bootstrap_outbox(bootstrap_id,tenant_id,client_id,owner_jiacn,task_id,
              source_business_action_id,payload_hash,requirement_revision,requirement_anchor,assignment_revision,
              target_agent_id,grant_id,grant_version,permitted_operation,reference_summary_json,reference_summary_sha256,
              status,admitted_conversation_id,admitted_request_id,created_at)
            VALUES ('boot','t','c','owner','1',?,?,1,'a',1,'agent','grant',1,'EXECUTE','[]',?,'ADMITTED','conv','req',1)
            """, "ASSIGN_AND_START:fixed-tool-"+"%064x".formatted(1),sha,sha);
        db.update("INSERT INTO chat_interaction_step VALUES ('1','t','c','owner','conv','req',1,'grant',1,'RESULT_COMMITTED')");
        var entry=orders.history(me,null).items().getFirst();
        assertTrue(entry.readOnly());assertEquals("历史成果",entry.title());
        var detail=orders.detail(me,code,"1");assertTrue(detail.readOnly());assertTrue(detail.inputRefs().isEmpty());
        assertEquals(new ToolOrderHistory.History("历史成果","conv","out","b".repeat(64)),detail.history());
        assertThrows(PositionSkillException.class,()->orders.detail(new Actor("other","t","c","owner"),code,"1"));
        db.update("UPDATE chat_interaction_step SET grant_id='different'");
        assertNull(orders.detail(me,code,"1").history());assertTrue(orders.history(me,null).items().isEmpty());
    }

    @Test void originalMaterialRequiresExactActiveLinkAndVersionNotLatest(){
        place(1,me,sha);
        db.execute("CREATE TABLE agent_personal_workspace_task_file_link(tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,task_id TEXT,file_id TEXT,file_version INT,link_role TEXT,link_state TEXT)");
        db.execute("CREATE TABLE agent_personal_workspace_file(tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,file_id TEXT,state TEXT)");
        db.execute("CREATE TABLE agent_personal_workspace_file_version(tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,file_id TEXT,version INT)");
        db.update("UPDATE agent_task_creation_operation SET input_refs_json=JSON_ARRAY(JSON_OBJECT('fileId','f','version',2))");
        db.update("INSERT INTO agent_personal_workspace_task_file_link VALUES ('t','c','owner','1','f',2,'INPUT','ACTIVE')");
        db.update("INSERT INTO agent_personal_workspace_file VALUES ('t','c','owner','f','ACTIVE')");
        db.update("INSERT INTO agent_personal_workspace_file_version VALUES ('t','c','owner','f',3),('t','c','another','f',2)");
        assertTrue(orders.detail(me,code,"1").inputRefs().isEmpty());
        db.update("INSERT INTO agent_personal_workspace_file_version VALUES ('t','c','owner','f',2)");
        assertEquals(List.of(new ToolOrderHistory.Input("f","2")),orders.detail(me,code,"1").inputRefs());
        db.update("UPDATE agent_personal_workspace_task_file_link SET link_state='DETACHED'");
        assertTrue(orders.detail(me,code,"1").inputRefs().isEmpty());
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
