package cn.jia.agent.api;

import cn.jia.agent.mapper.PrivateToolCallReceiptMapper;
import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.PersonalWorkspaceExecutionService.RuntimeScope;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.SkillExecutionService.DraftLimit;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Real author CAS and receipt mapper, behind a stand-in for the execution root lock. */
class PrivateDraftLimitMySqlTest extends SkillManagementMySqlFixture {
    final QuickToolMapper.Owner owner = new QuickToolMapper.Owner("tenant", "client", "owner");
    final String code = "t_" + "a".repeat(22);
    final String text = "原文\n周末出发";
    final RunningExecutionEndpoint.Call<ExecutionQuickToolsController.Input> call = new RunningExecutionEndpoint.Call<>(
            new RuntimeScope("tenant", "client", "owner", "agent", "instance"), "exec", "run", null, "a".repeat(64), null, null);
    QuickToolMapper tools;
    JdbcTemplate jdbc;
    TransactionTemplate tx;
    ExecutionQuickToolsController controller;
    DraftLimit limit;

    @BeforeEach void setup() throws Exception {
        var database = "draft_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        var ds = source(database);
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-quick-tool-v1.sql"),
                new ClassPathResource("db/agent-private-tool-call-v1.sql")).execute(ds);
        jdbc.execute("CREATE TABLE fixture_execution(id INT PRIMARY KEY) ENGINE=InnoDB");
        jdbc.update("INSERT INTO fixture_execution VALUES(1)");
        var config = new Configuration();
        config.addMapper(PrivateToolCallReceiptMapper.class);
        config.addMapper(QuickToolMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(ds);
        var session = new SqlSessionTemplate(factory.getObject());
        tools = session.getMapper(QuickToolMapper.class);
        var receipts = new PrivateToolCallReceipts(session.getMapper(PrivateToolCallReceiptMapper.class));
        controller = new ExecutionQuickToolsController(null, tools, null, receipts, null, new QuickToolLifecycle(tools, null, false));
        assertEquals(1, tools.create(owner, code, SkillCanonicalJson.write(document("原文")), 10));
        var row = tools.owned(owner, code);
        limit = new DraftLimit(code, 1, PublishedToolOrders.draftSha(code, 1, row.document()), text);
    }

    Map<String,String> document(String description) {
        return Map.of("operation", "idea", "title", "清单", "description", description);
    }
    String invoke(String verb, DraftLimit scope) {
        return tx.execute(status -> {
            jdbc.queryForObject("SELECT id FROM fixture_execution WHERE id=1 FOR UPDATE", Integer.class);
            var result = (Map<?,?>) controller.restricted(call, owner, scope, verb,
                    Map.of("op", "edit", "code", code, "revision", 1, "document", document(scope.description())));
            return result.get("revision").toString();
        });
    }
    void verifyState(long revision, String description, int receipts) {
        var row = tools.owned(owner, code);
        assertEquals(revision, row.revision());
        assertFalse(row.published() || row.listed());
        assertEquals(description, jdbc.queryForObject("SELECT draft_json->>'$.description' FROM agent_quick_tool", String.class));
        assertEquals(receipts, jdbc.queryForObject("SELECT COUNT(*) FROM agent_private_tool_call_receipt", Integer.class));
    }
    @Test void concurrentRepeatAndReceiptReplayOnlyChangeOnce() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> invoke("commit", limit));
            var second = pool.submit(() -> invoke("commit", limit));
            assertEquals("2", first.get());
            assertEquals("2", second.get());
        }
        assertEquals("2", invoke("receipt", limit));
        var altered = new DraftLimit(code, 1, limit.draftSha(), "改写");
        assertEquals(409, assertThrows(PositionSkillException.class, () -> invoke("commit", altered)).status());
        verifyState(2, text, 1);
    }
    @Test void receiptFailureRollsBackDescriptionAndVersion() {
        jdbc.execute("CREATE TRIGGER reject_receipt BEFORE INSERT ON agent_private_tool_call_receipt FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture rejection'");
        var failure = assertThrows(org.springframework.dao.DataAccessException.class, () -> invoke("commit", limit));
        assertTrue(failure.getMostSpecificCause().getMessage().contains("fixture rejection"));
        verifyState(1, "原文", 0);
    }
    @Test void authorEditBeforeCommitWinsWithoutReceipt() {
        assertEquals(1, tools.editBasics(owner, code, 1, "清单", "另一页", 11));
        assertEquals(409, assertThrows(PositionSkillException.class, () -> invoke("commit", limit)).status());
        verifyState(2, "另一页", 0);
    }
    @Test void identicalDescriptionAcknowledgedWithoutNewVersion() {
        var same = new DraftLimit(code, 1, limit.draftSha(), "原文");
        assertEquals("1", invoke("commit", same));
        assertEquals("1", invoke("receipt", same));
        verifyState(1, "原文", 1);
    }
    @Test void admissionChecksCurrentOwnerAndDigestButReplayCanObserveOwnNewVersion() {
        var authority = new PrivateDraftAuthorityImpl(tools);
        var scope = new cn.jia.agent.service.PersonalWorkspaceExecutionService.OwnerScope("tenant", "client", "owner");
        var foreign = new cn.jia.agent.service.PersonalWorkspaceExecutionService.OwnerScope("tenant", "other", "owner");
        tx.executeWithoutResult(status -> {
            assertTrue(authority.owned(scope, code));
            assertFalse(authority.owned(foreign, code));
            assertEquals("UNAVAILABLE", authority.check(foreign, limit, true).name());
            assertEquals("CURRENT", authority.check(scope, limit, false).name());
            assertEquals("CHANGED", authority.check(scope, new DraftLimit(code, 1, "0".repeat(64), text), false).name());
            assertEquals(1, tools.editBasics(owner, code, 1, "清单", text, 11));
            assertEquals("CHANGED", authority.check(scope, limit, false).name());
            assertEquals("CURRENT", authority.check(scope, limit, true).name());
        });
    }
}
