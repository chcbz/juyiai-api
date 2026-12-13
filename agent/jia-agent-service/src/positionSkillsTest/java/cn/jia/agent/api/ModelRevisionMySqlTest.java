package cn.jia.agent.api;

import cn.jia.agent.mapper.hosting.PersonaModelHostingStore;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class ModelRevisionMySqlTest extends SkillManagementMySqlFixture {
    @Test void migrateExistingRowsThenFenceScopePlanRollbackAndAba() {
        admin.execute("CREATE DATABASE model_sync CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var ds = source("model_sync");
        var db = new JdbcTemplate(ds);
        db.execute("""
            CREATE TABLE economy_hosting_rent_plan(tenant_id VARCHAR(50),client_id VARCHAR(50),plan_id VARCHAR(100),
                plan_version BIGINT,amount_wen BIGINT,period_seconds BIGINT,currency VARCHAR(10),status VARCHAR(10),
                PRIMARY KEY(tenant_id,client_id,plan_id,plan_version))
            """);
        db.execute("CREATE TABLE agent_runtime(id BIGINT PRIMARY KEY,execution_model VARCHAR(200))");
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-persona-model-hosting.sql")).execute(ds);
        db.update("INSERT INTO economy_hosting_rent_plan VALUES ('t','c','p',7,5,30,'WEN','ACTIVE'),('t','c','q',8,5,30,'WEN','DISABLED')");
        db.update("INSERT INTO economy_hosting_model_plan VALUES ('t','c','a','p',7),('t','c','b','p',7),('t','c','x','q',8)");
        db.update("INSERT INTO agent_persona_model(tenant_id,client_id,persona_code,model_id) VALUES ('t','c','one','a'),('t','c','two','a')");
        new ResourceDatabasePopulator(new ClassPathResource("db/agent-persona-model-revision.sql"),
                new ClassPathResource("db/agent-runtime-model-sync.sql")).execute(ds);
        var store = new PersonaModelHostingStore(db);
        assertFalse(store.changeModel("t","c","one","a","x"));
        assertFalse(store.changeModel("t","other","one","a","b"));
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(tx -> {
            assertTrue(store.changeModel("t","c","one","a","b"));
            assertEquals(2L,store.find("t","c","one").revision());
            tx.setRollbackOnly();
        });
        assertEquals(1L,store.find("t","c","one").revision());
        assertTrue(store.changeModel("t","c","one","a","b"));
        assertFalse(store.changeModel("t","c","one","a","b"));
        db.update("UPDATE agent_persona_model SET model_id='a' WHERE tenant_id='t' AND client_id='c'");
        var rows = store.list("t","c");
        assertEquals(3L,rows.get("one").revision());
        assertEquals(1L,rows.get("two").revision());
        assertEquals(7L,rows.get("one").planVersion());
    }
}
