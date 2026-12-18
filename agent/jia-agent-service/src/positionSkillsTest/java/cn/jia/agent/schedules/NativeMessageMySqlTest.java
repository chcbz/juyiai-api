package cn.jia.agent.schedules;

import cn.jia.agent.api.NativeMessageController;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.core.entity.JsonRequest;
import cn.jia.agent.entity.skill.SkillManagedStateEntity;
import cn.jia.agent.mapper.MessageSendMapper;
import cn.jia.agent.mapper.ToolScheduleMapper;
import cn.jia.agent.service.HallRequestDraftService;
import java.util.Map;
import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.messaging.MessageSendSkill;
import cn.jia.agent.messaging.VideoResultSkill;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.security.AgentRuntimeAuthentication;
import cn.jia.agent.security.AgentRuntimeAuthenticationService.Proof;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import cn.jia.agent.service.PersonalWorkspaceExecutionService.*;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import cn.jia.agent.service.TaskResultActionService;
import cn.jia.agent.service.ToolResultActions;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.ByteArrayInputStream;
import java.util.List;
import static cn.jia.agent.position.PositionSkillService.hash;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Private mysqld, real migration/mapper, no external messages or production identities. */
class NativeMessageMySqlTest extends SkillManagementMySqlFixture {
    @Test void receiptMigrationAndScopedOwnerDelivery() throws Exception {
        admin.execute("CREATE DATABASE native_mail CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var ds=source("native_mail");
        var db=new JdbcTemplate(ds);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-message-send-v1.sql")).execute(ds);
        db.update("INSERT INTO agent_message_receipt VALUES (?,?, 'g','SENDING',1,NULL)","1".repeat(64),"2".repeat(64));
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-message-runtime-v2.sql")).execute(ds);
        db.execute("CREATE TABLE agent_identity_registry(id INT,binding_id INT,tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,canonical_agent_id TEXT,lifecycle_status TEXT,canonical_type TEXT)");
        db.execute("CREATE TABLE agent_persona_binding(id INT,client_id TEXT,jiacn TEXT,tenant_id TEXT,status INT,bound_at BIGINT,persona_code TEXT,agent_id TEXT)");
        db.execute("CREATE TABLE agent_identity_alias(registry_id INT,tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,alias_value TEXT,canonical_agent_id TEXT,alias_type TEXT,alias_status TEXT,valid_from BIGINT,valid_to BIGINT,audit_reason TEXT)");
        db.update("INSERT INTO agent_identity_registry VALUES(1,1,'t','c','me','a','ACTIVE','PERSONAL')");
        db.update("INSERT INTO agent_persona_binding VALUES(1,'c','me','t',1,1,'role','a')");
        var config=new Configuration();config.setMapUnderscoreToCamelCase(true);config.addMapper(MessageSendMapper.class);
        var factory=new SqlSessionFactoryBean();factory.setConfiguration(config);factory.setDataSource(ds);
        var rows=new SqlSessionTemplate(factory.getObject()).getMapper(MessageSendMapper.class);
        assertEquals("UNKNOWN",rows.receipt("1".repeat(64)).outcome());
        var installed=mock(InstalledSkillDescriptorLookup.class);
        var managed=mock(SkillManagementMapper.class);
        var scope=new Scope("t","c","me","a");
        var sha="f".repeat(64);
        var descriptor=new InstalledSkillDescriptorLookup.Descriptor("message-send","2.0.0","install",sha,null,null,"rt","host",null,true);
        when(installed.readCurrent(scope)).thenReturn(new InstalledSkillDescriptorLookup.Snapshot(List.of(descriptor)));
        when(managed.lockState("t","c","a","message-send")).thenReturn(new SkillManagedStateEntity().setDesiredEnabled(true).setActiveInstallationId("install"));
        var skill=new MessageSendSkill(installed,managed,rows,true);
        var proof=new Proof(new AgentRuntimeAuthentication.Scope("t","c","me","a","instance"),"rt","host",1,"session",1,1);
        var exec=mock(PersonalWorkspaceExecutionService.class);
        var owner=new OwnerScope("t","c","me");
        var content="原始成果\n第二行";
        var artifact=new TaskResultActionService.Artifact("task","exec","conv","worker","out",hash(content));
        when(exec.get(owner,"exec")).thenReturn(new ExecutionView("exec","task","run","conv","worker","OUTPUT_COMMITTED",null,null,1,"text/plain",List.of(),null,"CONVERSATION",null,null,null));
        when(exec.openConversationOutput(owner,"exec","run","out")).thenAnswer(i->new ConversationDownload("exec","out","report.txt","text/plain",artifact.sha(),content.getBytes(UTF_8).length,new ByteArrayInputStream(content.getBytes(UTF_8))));
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-quick-tool-order-v1.sql")).execute(ds);
        var sessions=mock(AgentRuntimeAuthenticationService.class);
        when(sessions.currentRegisteredProof("t","c","a")).thenReturn(proof);
        var video=new VideoResultSkill(installed,managed,sessions,true);
        var hints=new java.util.ArrayList<Object>();
        var actions=new ToolResultActions(exec,skill,video,db,hints::add);
        var hint=new cn.jia.agent.entity.MessageWorkAvailable("t","c","me","a");
        String insert="""
            INSERT INTO agent_quick_tool_order(operation_sha,request_sha,tenant_id,client_id,owner_jiacn,payer,code,
                publication_sha,task_id,price_wen,acceptance_mode,acceptance_status,result_action)
            VALUES(?,?,'t','c','me','payer','code',?, ?,0,'auto','pending',?)
            """;
        String snapshot="""
                {"protocol":"runtime-v1","skill":"message-send","agent":"a","title":"报告","parameters":{"channel":"EMAIL","account":"test@example.org"},"deadline":9999999999999}
                """;
        var text=hash("text");
        db.update(insert,text,sha,sha,"task",snapshot);
        java.util.function.Function<String,String> load=key->db.queryForObject("SELECT result_action FROM agent_quick_tool_order WHERE operation_sha=?",String.class,key);
        assertTrue(actions.takeMessage(proof,"install",sha).isEmpty());
        var principal=mock(AgentRuntimeAuthentication.class);
        when(principal.isAuthenticated()).thenReturn(true);
        when(principal.getPrincipal()).thenReturn(proof.scope());when(principal.getDetails()).thenReturn(proof);
        var auth=mock(AgentRuntimeAuthenticationService.class);
        var controller=new NativeMessageController(auth,skill,actions);
        var probe=new JsonRequest<>(1,"probe",new NativeMessageController.Take("install",sha,null));
        assertThrows(IllegalArgumentException.class,()->controller.take(null,probe));
        assertFalse(actions.hasPendingMessage(proof));
        assertEquals(200,controller.take(principal,probe).getStatusCode().value());
        verifyNoInteractions(auth,installed);
        doThrow(new IllegalArgumentException("stale")).when(auth).withNativeFence(eq(principal),any());
        var explicit=new JsonRequest<>(1,"send",new NativeMessageController.Take("install",sha,text));
        assertThrows(IllegalArgumentException.class,()->controller.take(principal,explicit));
        var initial=load.apply(text);
        tx.executeWithoutResult(t->{
            assertThrows(TaskResultActionService.Pending.class,()->actions.execute(owner,text,initial,artifact));
            assertTrue(hints.isEmpty());t.setRollbackOnly();
        });
        assertTrue(hints.isEmpty());
        assertThrows(TaskResultActionService.Pending.class,()->actions.execute(owner,text,initial,artifact));
        assertThrows(TaskResultActionService.Pending.class,()->actions.execute(owner,text,initial,artifact));
        assertEquals(java.util.List.of(hint),hints);
        assertTrue(actions.hasPendingMessage(proof));
        assertThrows(IllegalArgumentException.class,()->controller.take(principal,probe));
        verify(auth,times(2)).withNativeFence(eq(principal),any());
        db.update("UPDATE agent_persona_binding SET status=0");
        assertFalse(actions.hasPendingMessage(proof));
        assertTrue(actions.takeMessage(proof,"install",sha).isEmpty());
        db.update("UPDATE agent_persona_binding SET status=1");
        db.update("UPDATE agent_identity_registry SET lifecycle_status='INACTIVE'");
        assertTrue(actions.takeMessage(proof,"install",sha).isEmpty());
        db.update("UPDATE agent_identity_registry SET lifecycle_status='ACTIVE'");
        db.update("UPDATE agent_persona_binding SET agent_id='legacy'");
        assertTrue(actions.takeMessage(proof,"install",sha).isEmpty());
        db.update("INSERT INTO agent_identity_alias VALUES(1,'t','c','me','legacy','a','LEGACY_AGENT_ID','ACTIVE',1,NULL,'migration')");
        tx.executeWithoutResult(t->{assertEquals(1,actions.takeMessage(proof,"install",sha).size());t.setRollbackOnly();});
        db.update("UPDATE agent_identity_alias SET valid_to=2");
        assertTrue(actions.takeMessage(proof,"install",sha).isEmpty());
        db.update("UPDATE agent_persona_binding SET agent_id='a'");
        assertThrows(PositionSkillException.class,()->tx.execute(t->actions.takeMessage(proof,"wrong",sha)));
        tx.executeWithoutResult(t->{assertEquals(1,actions.takeMessage(proof,"install",sha).size());t.setRollbackOnly();});
        var ticket=tx.execute(t->actions.takeMessage(proof,"install",sha).getFirst());
        assertEquals(content,ticket.content());assertEquals("test@example.org",ticket.account());
        assertTrue(ticket.claim().startsWith("r:") && ticket.claim().length()<=36);
        assertTrue(actions.takeMessage(proof,"install",sha).isEmpty());
        assertThrows(TaskResultActionService.Pending.class,()->actions.execute(owner,text,load.apply(text),artifact));
        var changed=new Proof(proof.scope(),"rt","host",2,"other",1,1);
        assertThrows(PositionSkillException.class,()->actions.finishMessage(changed,text,ticket.claim(),"ACCEPTED"));
        tx.executeWithoutResult(t->actions.finishMessage(proof,text,ticket.claim(),"ACCEPTED"));
        assertTrue(actions.execute(owner,text,load.apply(text),artifact));
        assertThrows(PositionSkillException.class,()->actions.finishMessage(proof,text,ticket.claim(),"ACCEPTED"));
        assertFalse(actions.execute(owner,text,load.apply(text),new TaskResultActionService.Artifact("task","exec","conv","worker","out",sha)));
        db.update("UPDATE agent_quick_tool_order SET acceptance_status='accepted',task_id='old' WHERE operation_sha=?",text);
        // No recipient grants or delivery queue. Only a terminal BV receipt uses the video table.
        var order=hash("video");
        var all=new java.util.ArrayList<>(List.of(descriptor));
        for(String key:List.of("video-create","bilibili-publish")){
            all.add(new InstalledSkillDescriptorLookup.Descriptor(key,"1.0.0",key,sha,null,null,"rt","host",null,true));
            when(managed.lockState("t","c","a",key)).thenReturn(new SkillManagedStateEntity().setDesiredEnabled(true).setActiveInstallationId(key));
        }
        when(installed.readCurrent(scope)).thenReturn(new InstalledSkillDescriptorLookup.Snapshot(all));

        var select=new VideoResultSkill.Selection("123",sha,new VideoResultSkill.Pin("video-create",sha),new VideoResultSkill.Pin("bilibili-publish",sha));
        assertThrows(PositionSkillException.class,()->video.boundMid(scope,sha));
        tx.executeWithoutResult(t->assertTrue(actions.takeVideo(proof,select).isEmpty()));
        clearInvocations(installed);
        tx.executeWithoutResult(t->assertTrue(actions.takeVideo(proof,select).isEmpty()));
        verifyNoInteractions(installed);
        assertThrows(PositionSkillException.class,()->video.boundMid(scope,sha));
        var registration=new VideoResultSkill.Registration(select,9999999999999L);
        tx.executeWithoutResult(t->assertTrue(actions.registerDevice(proof,registration)));
        assertEquals("123",video.boundMid(scope,sha));
        when(sessions.currentRegisteredProof("t","c","a")).thenReturn(changed);
        assertThrows(PositionSkillException.class,()->video.boundMid(scope,sha));
        when(sessions.currentRegisteredProof("t","c","a")).thenReturn(proof);
        assertThrows(PositionSkillException.class,()->tx.execute(t->actions.registerDevice(proof,new VideoResultSkill.Registration(select,1L))));
        var invalid=new VideoResultSkill.Selection("123",sha,new VideoResultSkill.Pin("wrong",sha),select.publisher());
        assertThrows(PositionSkillException.class,()->tx.execute(t->actions.registerDevice(proof,new VideoResultSkill.Registration(invalid,9999999999999L))));
        assertThrows(PositionSkillException.class,()->video.boundMid(new Scope("t","c","other","a"),sha));
        assertThrows(PositionSkillException.class,()->video.boundMid(scope,hash("other publication")));
        tx.executeWithoutResult(t->{
            actions.registerDevice(proof,new VideoResultSkill.Registration(new VideoResultSkill.Selection("321",sha,select.creator(),select.publisher()),9999999999999L));
            t.setRollbackOnly();
        });
        assertEquals("123",video.boundMid(scope,sha));
        String intent="""
                {"protocol":"runtime-v1","skill":"bilibili-publish","agent":"a","title":"报告","parameters":{"channel":"EMAIL","account":"test@example.org","mid":"123","publish":"PUBLIC"},"deadline":9999999999999}
                """;
        db.update(insert,order,sha,sha,"task",intent);
        assertFalse(actions.execute(owner,order,intent.replace("PUBLIC","DRAFT"),artifact));
        assertThrows(TaskResultActionService.Pending.class,()->actions.execute(owner,order,load.apply(order),artifact));
        var work=new cn.jia.agent.entity.ResultWorkAvailable("t","c","me","a");
        assertEquals(List.of(hint,work),hints);
        assertThrows(TaskResultActionService.Pending.class,()->actions.execute(owner,order,load.apply(order),artifact));
        assertEquals(List.of(hint,work,work),hints);hints.subList(1,3).clear();
        assertTrue(actions.takeVideo(proof,new VideoResultSkill.Selection("321",sha,select.creator(),select.publisher())).isEmpty());
        clearInvocations(installed);
        var job=tx.execute(t->actions.takeVideo(proof,select).getFirst());
        verify(installed, times(2)).readCurrent(scope);
        assertEquals(content,job.content());assertTrue(actions.takeVideo(proof,select).isEmpty());
        var seal=new VideoResultSkill.Update(select,order,job.claim(),sha,null);
        assertEquals("CHECK",actions.updateVideo(proof,"seal",seal));
        assertThrows(PositionSkillException.class,()->actions.updateVideo(proof,"seal",seal));
        tx.executeWithoutResult(t->assertTrue(actions.takeVideo(proof,select).isEmpty()));
        assertThrows(TaskResultActionService.Pending.class,()->actions.execute(owner,order,load.apply(order),artifact));
        assertTrue(actions.takeMessage(proof,"install",sha).isEmpty());
        db.update("UPDATE agent_quick_tool_order SET result_action=JSON_SET(result_action,'$.receipt.until',0) WHERE operation_sha=?",order);
        var check=tx.execute(t->actions.takeVideo(proof,select).getFirst());
        assertEquals("CHECK",check.phase());assertNull(check.content());
        String bv="BV1234567890";
        assertThrows(PositionSkillException.class,()->actions.updateVideo(proof,"public",new VideoResultSkill.Update(select,order,check.claim(),hash("other"),bv)));
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-video-result-v1.sql")).execute(ds);
        tx.executeWithoutResult(t->{
            assertEquals("PUBLIC",actions.updateVideo(proof,"public",new VideoResultSkill.Update(select,order,check.claim(),sha,bv)));
            assertEquals(java.util.List.of(hint),hints);
        });
        assertEquals(java.util.List.of(hint,hint),hints);
        assertThrows(TaskResultActionService.Pending.class,()->actions.execute(owner,order,load.apply(order),artifact));
        var link=tx.execute(t->actions.takeMessage(proof,"install",sha).getFirst());
        assertEquals("https://www.bilibili.com/video/BV1234567890/",link.content());
        actions.finishMessage(proof,link.operation(),link.claim(),"ACCEPTED");
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_message_grant",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_message_receipt",Integer.class));
        assertTrue(actions.execute(owner,order,load.apply(order),artifact));
        assertTrue(actions.execute(owner,order,load.apply(order),artifact));
        assertTrue(actions.takeVideo(proof,select).isEmpty());assertTrue(actions.takeMessage(proof,"install",sha).isEmpty());
    }

    @Test void legacyMigrationAndRuleCursorAreAtomicAndOwnerScoped() throws Exception {
        admin.execute("CREATE DATABASE rule_cursor CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var ds=source("rule_cursor");
        var db=new JdbcTemplate(ds);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-tool-schedule-v1.sql")).execute(ds);
        db.execute("CREATE TABLE agent_quick_tool_order(tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,task_id TEXT,payer TEXT,code TEXT,publication_sha TEXT,acceptance_status TEXT)");
        var config=new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(ToolScheduleMapper.class);
        var factory=new SqlSessionFactoryBean();factory.setConfiguration(config);factory.setDataSource(ds);
        var rows=new SqlSessionTemplate(factory.getObject()).getMapper(ToolScheduleMapper.class);
        var owner=new HallRequestDraftService.OwnerScope("t","c","me");
        var other=new HallRequestDraftService.OwnerScope("t","c","other");
        var pin=new ToolScheduleMapper.Pin("payer","t_"+"a".repeat(22),"a".repeat(64),"role","读书","输入","摘要",null);
        var old=new ToolScheduleMapper.Fields("书","WEEKLY","2099-01-01",null);
        assertEquals(1,rows.insert(owner,"old","a","a".repeat(64),old,100,10,pin));
        db.execute("ALTER TABLE agent_tool_schedule DROP COLUMN rule_json, DROP COLUMN completed, DROP COLUMN previous_at");
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-tool-schedule-v2-upgrade.sql")).execute(ds);
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-commission-run-v1.sql")).execute(ds);
        var original=rows.find(owner,"old");
        assertEquals(100L,original.nextAt());assertEquals(1,original.revision());assertNull(original.ruleJson());
        assertNull(rows.find(other,"old"));
        Map<String,Object> rule=Map.of("mode","INTERVAL","every",90,"unit","MINUTES","start","2026-01-01T09:00","count",2);
        var fields=new ToolScheduleMapper.Fields("书","RULE","9999-12-31",null,rule);
        assertEquals(1,rows.insert(owner,"new","a","b".repeat(64),fields,200,20,pin));
        assertEquals(rule,ToolSchedules.decode(rows.lock(owner,"new").ruleJson()));
        assertEquals(0,rows.advance(other,"new",200,300L,"ACTIVE","CREATED","t1"));
        tx.executeWithoutResult(status->{
            assertEquals(1,rows.advance(owner,"new",200,300L,"ACTIVE","CREATED","t1"));
            status.setRollbackOnly();
        });
        assertEquals(0,rows.due("t","c","new",200).completed());
        assertEquals(1,rows.advance(owner,"new",200,300L,"ACTIVE","CREATED","t1"));
        assertEquals(0,rows.advance(owner,"new",200,300L,"ACTIVE","CREATED","t1"));
        assertEquals(1,rows.change(owner,"new",2,"PAUSED",null,fields));
        assertNull(rows.due("t","c","new",300));
        assertEquals(1,rows.change(owner,"new",3,"ACTIVE",300L,fields));
        assertEquals(1,rows.advance(owner,"new",300,400L,"ACTIVE","SKIPPED",null));
        var dispatch=rows.due("t","c","new",400);
        assertEquals(1,dispatch.completed());assertEquals(200L,dispatch.previousAt());
        assertEquals(20L,dispatch.createdAt());assertEquals(rule,ToolSchedules.decode(dispatch.ruleJson()));
        String snapshot="{\"input\":\"书\"}";
        String run=java.util.UUID.randomUUID().toString();
        Runnable record=()->rows.recordRun(owner,"new",dispatch,run,450,"CREATED",null,"t2",snapshot,hash(snapshot));
        tx.executeWithoutResult(status->{
            record.run();
            assertEquals(1,rows.advance(owner,"new",400,null,"ENDED","CREATED","t2"));
            status.setRollbackOnly();
        });
        assertTrue(rows.history(owner,"new",null).isEmpty());
        record.run();
        assertThrows(org.springframework.dao.DuplicateKeyException.class,()->rows.recordRun(owner,"new",dispatch,
                java.util.UUID.randomUUID().toString(),451,"SKIPPED","EXPIRED",null,snapshot,hash(snapshot)));
        assertNull(rows.history(owner,"new",null).getFirst().taskId());
        db.update("INSERT INTO agent_quick_tool_order VALUES ('t','c','me','t2','payer',?,?,'accepted')",pin.code(),pin.sha());
        var item=rows.history(owner,"new",null).getFirst();
        assertEquals("t2",item.taskId());assertEquals("ACCEPTED",item.acceptanceStatus());assertEquals("书",item.input());
        assertTrue(rows.history(other,"new",null).isEmpty());assertNull(rows.source(other,"t2"));
        assertTrue(rows.history(owner,"new",run).isEmpty());assertEquals(run,rows.source(owner,"t2").runId());
        assertEquals(1,rows.advance(owner,"new",400,null,"ENDED","CREATED","t2"));
        assertEquals(2,rows.find(owner,"new").completed());assertNull(rows.due("t","c","new",500));
    }
}
