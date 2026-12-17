package cn.jia.chat.service;

import cn.jia.agent.entity.WorkspaceExecutionProjectionHint;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import cn.jia.chat.dao.*;
import cn.jia.chat.deliberation.ChatDeliberationDao;
import cn.jia.chat.service.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkspaceProjectionQueryMySqlTest extends SkillManagementMySqlFixture {
    String database;
    JdbcTemplate jdbc;
    ChatBountyAssetProjector projector;
    @BeforeEach void setup() throws Exception {
        database="cyf_projection_"+UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE `"+database+"` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        jdbc=new JdbcTemplate(source(database));
        jdbc.execute("CREATE TABLE chat_interaction_step (tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),request_id VARCHAR(100),step_id VARCHAR(100),kind VARCHAR(30),state VARCHAR(30))");
        jdbc.execute("CREATE TABLE chat_step_execution_link (tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),step_id VARCHAR(100),execution_id VARCHAR(100),state VARCHAR(30))");
        jdbc.execute("CREATE TABLE agent_personal_workspace_execution (tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),execution_id VARCHAR(100),execution_mode VARCHAR(30),execution_state VARCHAR(30),execution_protocol_version INT,KEY execution_scope(tenant_id,client_id,execution_id))");
        projector=new ChatBountyAssetProjector(jdbc,mock(ChatDeliberationService.class),mock(ChatDeliberationDao.class),
                mock(ChatConversationDao.class),mock(ChatMessageDao.class),mock(PersonalWorkspaceExecutionService.class),mock(ChatConversationEventBroker.class), new cn.jia.core.security.FixedTenantAdmissionPolicy("0",null));
    }
    @AfterEach void cleanup() {
        if(database!=null && database.matches("cyf_projection_[0-9a-f]{32}"))admin.execute("DROP DATABASE `"+database+"`");
    }
    void row(String id,String state,int protocol) {
        jdbc.update("INSERT INTO chat_interaction_step VALUES ('0','client','owner','request',?,'EXECUTE','RUNNING')","step-"+id);
        jdbc.update("INSERT INTO chat_step_execution_link VALUES ('0','client','owner',?,?,'RUNNING')","step-"+id,id);
        jdbc.update("INSERT INTO agent_personal_workspace_execution VALUES ('0','client','owner',?,'CONVERSATION',?,?)",id,state,protocol);
    }
    @Test void exactLookupAndCompensationShareTerminalPredicate() {
        row("ok","RESULT_COMMITTED",6);row("failed","FAILED",6);row("revoked","INPUTS_REVOKED",6);row("cancelled","CANCELLED",6);
        row("queued","QUEUED",6);row("retired","RESULT_COMMITTED",4);row("retired5","RESULT_COMMITTED",5);
        var hint=new WorkspaceExecutionProjectionHint("0","client","owner","ok");
        assertEquals(List.of("ok"),projector.pendingExecution(hint).stream().map(ChatBountyAssetProjector.Candidate::executionId).toList());
        assertEquals(Set.of("ok","failed","revoked","cancelled"),new HashSet<>(projector.pending(null,64).stream().map(ChatBountyAssetProjector.Candidate::executionId).toList()));
        assertEquals(List.of("cancelled"),projector.pendingExecution(new WorkspaceExecutionProjectionHint("0","client","owner","cancelled")).stream().map(ChatBountyAssetProjector.Candidate::executionId).toList());
        assertEquals(1,projector.pending(null,1).size());
        jdbc.update("UPDATE chat_step_execution_link SET state='RESULT_COMMITTED' WHERE execution_id='ok'");
        assertTrue(projector.pendingExecution(hint).isEmpty());
    }
    @Test void indexedJoinsStillRejectCollationAliasesBeforePagination() {
        for (String id : List.of("a", "b", "c", "d", "e")) row(id,"RESULT_COMMITTED",6);
        jdbc.update("UPDATE chat_step_execution_link SET step_id='STEP-a' WHERE execution_id='a'");
        jdbc.update("UPDATE chat_step_execution_link SET execution_id='b ' WHERE execution_id='b'");
        jdbc.update("UPDATE agent_personal_workspace_execution SET owner_jiacn='Owner' WHERE execution_id='c'");
        assertEquals(List.of("d"),projector.pending(null,1).stream().map(ChatBountyAssetProjector.Candidate::executionId).toList());
        assertEquals(List.of("e"),projector.pending("step-d",1).stream().map(ChatBountyAssetProjector.Candidate::executionId).toList());
        for (String id : List.of("a", "b", "c"))
            assertTrue(projector.pendingExecution(new WorkspaceExecutionProjectionHint("0","client","owner",id)).isEmpty());
    }
    @Test void autoReviewRequiresTheOriginalAdmittedRequestForWakeAndRecovery() {
        jdbc.execute("ALTER TABLE chat_interaction_step ADD task_id VARCHAR(50), ADD conversation_id VARCHAR(50), ADD assignment_revision BIGINT, ADD grant_id VARCHAR(50), ADD step_number INT");
        jdbc.execute("ALTER TABLE chat_interaction_step CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        jdbc.execute("""
            CREATE TABLE agent_task_bounty_bootstrap_outbox (tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),
              task_id VARCHAR(50),source_business_action_id VARCHAR(100),status VARCHAR(30),admitted_request_id VARCHAR(50),
              admitted_conversation_id VARCHAR(50),assignment_revision BIGINT,grant_id VARCHAR(50)) COLLATE utf8mb4_0900_bin
            """);
        jdbc.execute("""
            CREATE TABLE agent_quick_tool_order (operation_sha CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
              task_id VARCHAR(50),tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),result_action VARCHAR(50),
              acceptance_status VARCHAR(30),acceptance_mode VARCHAR(30),next_review_at BIGINT) COLLATE utf8mb4_bin
            """);
        jdbc.update("INSERT INTO agent_quick_tool_order VALUES ('abc','42','0','c','o',NULL,'pending','auto',100)");
        jdbc.update("INSERT INTO agent_task_bounty_bootstrap_outbox VALUES ('0','c','o','42','ASSIGN_AND_START:fixed-tool-abc','ADMITTED','first','conv',1,'grant')");
        jdbc.update("""
            INSERT INTO chat_interaction_step VALUES
              ('0','c','o','first','a','EXECUTE','FAILED','42','conv',1,'grant',1),
              ('0','c','o','later','b','EXECUTE','RESULT_COMMITTED','42','conv',1,'grant',1)
            """);
        String scan=ToolOrderAutoAcceptance.READY+" ORDER BY next_review_at,operation_sha LIMIT 8";
        String wake=ToolOrderAutoAcceptance.READY+" AND tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?";
        assertTrue(jdbc.queryForList(scan,100).isEmpty());
        assertTrue(jdbc.queryForList(wake,100,"0","c","o","42").isEmpty());
        jdbc.update("UPDATE chat_interaction_step SET state='RESULT_COMMITTED' WHERE request_id='first'");
        assertEquals(1,jdbc.queryForList(scan,100).size());
        assertEquals(1,jdbc.queryForList(wake,100,"0","c","o","42").size());
        assertTrue(jdbc.queryForList(scan,99).isEmpty());
        assertEquals(1,jdbc.queryForList(ToolOrderAutoAcceptance.RETRY,100,"abc").size());
        assertTrue(jdbc.queryForList(ToolOrderAutoAcceptance.RETRY,99,"abc").isEmpty());
        assertTrue(jdbc.queryForList(ToolOrderAutoAcceptance.RETRY,100,"other").isEmpty());
        jdbc.update("UPDATE agent_quick_tool_order SET operation_sha='ABC'");
        assertTrue(jdbc.queryForList(scan,100).isEmpty());
    }
    @Test void exactScopeRejectsCaseAndTrailingSpaceAliases() {
        row("exec","RESULT_COMMITTED",6);
        for(var hint:List.of(new WorkspaceExecutionProjectionHint("0","CLIENT","owner","exec"),
                new WorkspaceExecutionProjectionHint("0 ","client","owner","exec"),
                new WorkspaceExecutionProjectionHint("0","client","Owner","exec"),
                new WorkspaceExecutionProjectionHint("0","client","owner","EXEC"),
                new WorkspaceExecutionProjectionHint("0","client","owner","exec ")))
            assertTrue(projector.pendingExecution(hint).isEmpty());
    }
    @Test void recoveryPartitionsBeforeLimitAndExactHintCannotOverrideProcessScope() {
        row("a-foreign","RESULT_COMMITTED",6); row("b-other-client","RESULT_COMMITTED",6);
        row("c-local","RESULT_COMMITTED",6);
        for (String table : List.of("chat_interaction_step", "chat_step_execution_link", "agent_personal_workspace_execution")) {
            String key = table.equals("chat_interaction_step") ? "step_id" : "execution_id";
            jdbc.update("UPDATE " + table + " SET tenant_id='other' WHERE " + key + "=?",
                    key.equals("step_id") ? "step-a-foreign" : "a-foreign");
            jdbc.update("UPDATE " + table + " SET client_id='other-client' WHERE " + key + "=?",
                    key.equals("step_id") ? "step-b-other-client" : "b-other-client");
        }
        assertEquals("b-other-client",projector.pending(null,1).getFirst().executionId());
        assertTrue(projector.pendingExecution(new WorkspaceExecutionProjectionHint("other","client","owner","a-foreign")).isEmpty());
        projector=new ChatBountyAssetProjector(jdbc,mock(ChatDeliberationService.class),mock(ChatDeliberationDao.class),
                mock(ChatConversationDao.class),mock(ChatMessageDao.class),mock(PersonalWorkspaceExecutionService.class),
                mock(ChatConversationEventBroker.class),new cn.jia.core.security.FixedTenantAdmissionPolicy("0","client"));
        assertEquals("c-local",projector.pending(null,1).getFirst().executionId());
        assertTrue(projector.pendingExecution(new WorkspaceExecutionProjectionHint("0","other-client","owner","b-other-client")).isEmpty());
    }

    @Test void resultReadUsesRealSqlForNativeSixAndReadOnlyHistory() {
        jdbc.execute("ALTER TABLE chat_interaction_step ADD conversation_id VARCHAR(100), ADD conversation_generation BIGINT, ADD task_id VARCHAR(100), ADD request_revision BIGINT");
        jdbc.execute("ALTER TABLE agent_personal_workspace_execution ADD conversation_id VARCHAR(100), ADD task_id VARCHAR(100)");
        jdbc.execute("CREATE TABLE chat_request (tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),request_id VARCHAR(100),request_revision BIGINT,conversation_id VARCHAR(100),conversation_generation BIGINT,aggregate_state VARCHAR(30))");
        var conversations=mock(ChatConversationDao.class);
        when(conversations.findScopedById("owner","client","42")).thenReturn(new cn.jia.chat.entity.ChatConversationEntity().setTaskId("task").setLifecycleGeneration(1L));
        var identities=mock(HumanSenderIdentityResolver.class);
        when(identities.resolve(org.mockito.ArgumentMatchers.nullable(cn.jia.core.context.EsContext.class))).thenReturn(new ServerResolvedSender("user","Owner","owner","client",DisplayNameSource.JIACN));
        var tenants=mock(TenantScopeResolver.class);
        var auth=mock(org.springframework.security.core.Authentication.class);when(tenants.resolve(auth)).thenReturn("0");
        var skills=mock(cn.jia.agent.service.SkillExecutionService.class);
        var media=mock(cn.jia.chat.api.ChatBountyMediaController.class);
        var controller=new cn.jia.chat.api.ChatSkillResultController(jdbc,conversations,mock(ChatSkillSourceAccessService.class),skills,media,identities,tenants);
        var owner=new PersonalWorkspaceExecutionService.OwnerScope("0","client","owner");
        for(int protocol:List.of(4,5,6)) {
            String id="exec"+protocol, step="step"+protocol, request="request"+protocol;
            jdbc.update("INSERT INTO chat_interaction_step VALUES ('0','client','owner',?,?,'EXECUTE','RESULT_COMMITTED','42',1,'task',1)",request,step);
            jdbc.update("INSERT INTO chat_step_execution_link VALUES ('0','client','owner',?,?,'RESULT_COMMITTED')",step,id);
            jdbc.update("INSERT INTO agent_personal_workspace_execution VALUES ('0','client','owner',?,'CONVERSATION','RESULT_COMMITTED',?,'42','task')",id,protocol);
            jdbc.update("INSERT INTO chat_request VALUES ('0','client','owner',?,1,'42',1,'RESULT_COMMITTED')",request);
            var manifest=new LinkedHashMap<String,Object>();manifest.put("schemaVersion",protocol==4?1:2);manifest.put("data",Map.of("answer","ok"));manifest.put("artifacts",List.of());manifest.put("inputReceipts",List.of());
            if(protocol!=4)manifest.put("effectDependencies",List.of());
            String digest=ChatSkillSnapshotJson.sha(manifest);manifest.put("resultDigest",digest);manifest.put("manifestId","manifest_"+digest);
            when(skills.result(owner,id)).thenReturn(new cn.jia.agent.service.SkillExecutionService.ResultView(id,"RESULT_COMMITTED","COMPLETE",null,"a".repeat(64),4,manifest));
            when(media.outputs(request,step,auth)).thenReturn(org.springframework.http.ResponseEntity.ok(cn.jia.core.entity.JsonResult.success(List.of())));
            var body=controller.result("42",id,auth).getBody().getData();
            assertEquals("COMPLETE",body.get("phase"));assertEquals(2,body.get("schemaVersion"));assertEquals(request,body.get("requestId"));assertEquals(digest,body.get("resultSha256"));
            jdbc.update("UPDATE chat_step_execution_link SET owner_jiacn='foreign' WHERE execution_id=?",id);
            assertThrows(ChatDeliberationException.class,()->controller.result("42",id,auth));
        }
        verify(skills,never()).markProjected(any(),any(),any());
    }

}
