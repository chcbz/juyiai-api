package cn.jia.economy.service.impl;

import cn.jia.economy.config.EconomyMySqlTestFixture;
import cn.jia.economy.config.EconomySchemaInitializer;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import javax.sql.DataSource;
import static org.junit.jupiter.api.Assertions.*;

/** Real isolated MySQL: no production connection, no synthetic success without executing DDL. */
@EnabledIfEnvironmentVariable(named=EconomyMySqlTestFixture.URL_ENV, matches=".+")
class BudgetSchemaRetirementMySqlTest {
    private static final List<String> RETIRED=List.of("economy_history_feature_projection",
            "economy_task_benchmark_use_projection","economy_task_benchmark_use_stop",
            "economy_task_benchmark_use_grant","economy_task_estimator_current","economy_task_estimator_evidence");
    private final EconomyMySqlTestFixture fixture=new EconomyMySqlTestFixture();
    private JdbcTemplate jdbc;
    private DataSource source;
    @BeforeEach void open(){
        fixture.start();var db=fixture.newDatabase("retire");source=db.dataSource();jdbc=db.jdbc();
        new EconomySchemaInitializer(jdbc).afterPropertiesSet();
        install("db/economy-usage-capture.sql");
        jdbc.update("INSERT INTO economy_task_quote(quote_id,binding_sha256,tenant_id,client_id,owner_jiacn,task_id,payer_user_id,amount_wen,snapshot_json,created_at) VALUES('retained','binding','tenant','client','owner','task','payer',1,'{\"original\":true}',1)");
    }
    @AfterEach void close(){fixture.close();}
    private void install(String path){new ResourceDatabasePopulator(new ClassPathResource(path)).execute(source);}
    private void legacy(){install("schema-retirement/legacy-budget-six-tables.sql");}
    private void retire(){
        var sql=new ResourceDatabasePopulator(new ClassPathResource("db/economy-budget-legacy-retirement-v1.sql"));
        sql.setSeparator(";;");sql.execute(source);
    }
    private long exists(String name){return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=?",Long.class,name);}
    private void preserved(){
        assertEquals(1L,jdbc.queryForObject("SELECT amount_wen FROM economy_task_quote WHERE quote_id='retained'",Long.class));
        assertEquals("{\"original\":true}",jdbc.queryForObject("SELECT snapshot_json FROM economy_task_quote WHERE quote_id='retained'",String.class));
        for(String name:List.of("economy_account","economy_entry","economy_task_charge","economy_usage_capture","economy_task_cost_sample","economy_usage_capture_dispatch_group"))assertEquals(1,exists(name),name);
    }
    @Test void freshSchemaContainsNoRetiredTablesAndRetirementIsRepeatable(){
        for(String name:RETIRED)assertEquals(0,exists(name),name);
        retire();retire();preserved();
    }
    @Test void emptyHistoricalCatalogDropsSixTablesAndItsOwnedTriggerOnly(){
        legacy();for(String name:RETIRED)assertEquals(1,exists(name),name);
        retire();for(String name:RETIRED)assertEquals(0,exists(name),name);
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema=DATABASE() AND trigger_name='economy_benchmark_stop_lock'",Integer.class));
        retire();preserved();
    }
    @ParameterizedTest @ValueSource(strings={"economy_history_feature_projection","economy_task_benchmark_use_projection",
            "economy_task_benchmark_use_stop","economy_task_benchmark_use_grant","economy_task_estimator_current","economy_task_estimator_evidence"})
    void anyNonemptyTargetStopsBeforeDroppingAnyTable(String occupied){
        // Drifted/partially installed catalog is deliberately not trusted. Data alone prevents destructive cleanup.
        for(String name:RETIRED)jdbc.execute("CREATE TABLE `"+name+"`(original VARCHAR(100) NOT NULL) ENGINE=InnoDB");
        jdbc.update("INSERT INTO `"+occupied+"` VALUES('must survive')");
        var error=assertThrows(org.springframework.jdbc.datasource.init.ScriptException.class,this::retire);
        assertTrue(error.getMostSpecificCause().getMessage().contains("Nonempty "+occupied),error.toString());
        for(String name:RETIRED)assertEquals(1,exists(name),name);
        assertEquals("must survive",jdbc.queryForObject("SELECT original FROM `"+occupied+"`",String.class));preserved();
    }
    @Test void partialEmptyInstallationCanBeRetiredWithoutCreatingMissingTables(){
        jdbc.execute("CREATE TABLE economy_task_estimator_evidence(original VARCHAR(100)) ENGINE=InnoDB");
        retire();for(String name:RETIRED)assertEquals(0,exists(name),name);preserved();
    }
    @Test void externalForeignKeyStopsBeforeAnyDrop(){
        legacy();jdbc.execute("CREATE TABLE fixture_unrelated(id INT PRIMARY KEY,tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(100),group_sha CHAR(64),receipt_sha CHAR(64),FOREIGN KEY(tenant_id,client_id,owner_jiacn,group_sha,receipt_sha) REFERENCES economy_task_estimator_evidence(tenant_id,client_id,owner_jiacn,group_sha,receipt_sha)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin");
        var error=assertThrows(org.springframework.jdbc.datasource.init.ScriptException.class,this::retire);
        assertTrue(error.getMostSpecificCause().getMessage().contains("External foreign key"));
        for(String name:RETIRED)assertEquals(1,exists(name),name);preserved();
    }
    @Test void referencingViewStopsBeforeAnyDrop(){
        legacy();jdbc.execute("CREATE VIEW fixture_unrelated_view AS SELECT generation FROM economy_task_estimator_current");
        var error=assertThrows(org.springframework.jdbc.datasource.init.ScriptException.class,this::retire);
        assertTrue(error.getMostSpecificCause().getMessage().contains("A view still references"));
        for(String name:RETIRED)assertEquals(1,exists(name),name);preserved();
    }
    @Test void retiredOnlineEstimatorsAreNotApplicationBeans(){
        assertFalse(TaskBudgetEstimatorService.class.isAnnotationPresent(org.springframework.stereotype.Service.class));
        assertFalse(MeasuredHistoryEstimateEngine.class.isAnnotationPresent(org.springframework.stereotype.Service.class));
        assertThrows(ClassNotFoundException.class,()->Class.forName("cn.jia.economy.mapper.TaskCalibrationMapper"));
        assertThrows(ClassNotFoundException.class,()->Class.forName("cn.jia.economy.service.impl.TaskCalibrationCatalogService"));
    }
}
