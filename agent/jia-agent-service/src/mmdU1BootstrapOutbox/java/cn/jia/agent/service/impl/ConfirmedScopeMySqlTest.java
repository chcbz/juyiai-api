package cn.jia.agent.service.impl;

import cn.jia.agent.config.AgentTaskRequirementSnapshotSchemaInitializer;
import cn.jia.agent.dao.impl.AgentTaskMetaDaoImpl;
import cn.jia.agent.mapper.AgentTaskMetaMapper;
import cn.jia.agent.requirement.ConfirmedScope;
import cn.jia.agent.security.AuthenticatedRequirementConfirmationActor;
import cn.jia.agent.service.AgentTaskExecutionGrantService;
import cn.jia.agent.service.AgentTaskRequirementSnapshotService;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.agent.skill.*;
import cn.jia.agent.skill.quote.CapabilityQuoteSpec;
import cn.jia.agent.mapper.skill.*;
import cn.jia.agent.service.PositionAuthority;
import cn.jia.agent.config.skill.CapabilityQuoteSpecSchemaInitializer;
import cn.jia.core.context.EsContext;
import cn.jia.core.context.EsContextHolder;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Native JSON, additive migration and real MyBatis/JDBC transactions on this suite's private mysqld. */
class ConfirmedScopeMySqlTest extends SkillManagementMySqlFixture {
    private static final AgentTaskExecutionGrantService.Scope OWNER =
            new AgentTaskExecutionGrantService.Scope("0","client","owner");
    private static final List<String> TABLES=List.of("agent_task_requirement_snapshot","agent_task_current_requirement");
    private static final List<String> SCOPE_COLUMNS=List.of("scope_schema","scope_json","scope_sha256","scope_input_sha256","scope_confirmed_at");
    private String database;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AgentTaskMetaDaoImpl roots;
    private AgentTaskRequirementSnapshotServiceImpl service;
    private AgentTaskExecutionGrantService catalogues;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path packageScratch;
    private SkillPackagePublicationService publisher;
    private PublishedCapabilityQuoteSpecs specifications;
    private CapabilityQuoteSpecMapper specificationMapper;
    private final PositionAuthority.Scope publisherScope=new PositionAuthority.Scope("0","client","owner");
    private final PositionAuthority.Grant publisherGrant=new PositionAuthority.Grant("appointment",1,1,"agent",1,null,true);

    @BeforeEach void setup() throws Exception {
        database="cyf_scope_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE `"+database+"` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var source=source(database);jdbc=new JdbcTemplate(source);
        var manager=new DataSourceTransactionManager(source);tx=new TransactionTemplate(manager);
        for (String file:List.of("agent-task-requirement-snapshot-v1.sql","agent-task-current-requirement-v1.sql")) {
            String ddl=new ClassPathResource("db/"+file).getContentAsString(StandardCharsets.UTF_8);
            jdbc.execute(ddl.replaceAll("(?m)^ scope_[^\n]*\\n", ""));
        }
        new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet();
        jdbc.execute("CREATE TABLE agent_task_meta(id BIGINT AUTO_INCREMENT PRIMARY KEY,tenant_id VARCHAR(50) NOT NULL,"
                +"client_id VARCHAR(50) NOT NULL,owner_jiacn VARCHAR(50) NOT NULL,task_id VARCHAR(100) NOT NULL,"
                +"task_version BIGINT NOT NULL,current_event_version BIGINT NOT NULL,update_time BIGINT,"
                +"reward_status VARCHAR(20),assigned_agent_id VARCHAR(100),assigned_at BIGINT,started_at BIGINT,"
                +"KEY scope_root(tenant_id,client_id,owner_jiacn,task_id)) ENGINE=InnoDB COLLATE=utf8mb4_0900_ai_ci");
        jdbc.update("INSERT INTO agent_task_meta(tenant_id,client_id,owner_jiacn,task_id,task_version,current_event_version,reward_status) "
                +"VALUES ('0','client','owner','task',0,0,'open')");
        jdbc.execute("CREATE TABLE agent_task_funding(tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),"
                +"task_id VARCHAR(100)) ENGINE=InnoDB COLLATE=utf8mb4_0900_bin");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new ClassPathResource("db/economy-v0-skill-marketplace.sql")).execute(source);
        new CapabilityQuoteSpecSchemaInitializer(jdbc).afterPropertiesSet();
        var configuration=new MybatisConfiguration();configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(SkillCatalogMapper.class);configuration.addMapper(CapabilityQuoteSpecMapper.class);
        configuration.addMapper(AgentTaskMetaMapper.class);
        var factory=new MybatisSqlSessionFactoryBean();factory.setDataSource(source);factory.setConfiguration(configuration);
        var session=new SqlSessionTemplate(Objects.requireNonNull(factory.getObject()));
        roots=new AgentTaskMetaDaoImpl();
        var field=cn.jia.common.dao.BaseDaoImpl.class.getDeclaredField("baseMapper");field.setAccessible(true);
        field.set(roots,session.getMapper(AgentTaskMetaMapper.class));
        service=new AgentTaskRequirementSnapshotServiceImpl(jdbc,new AgentTaskMutationTransactionImpl(roots,manager));
        service.confirmationActor(new AuthenticatedRequirementConfirmationActor(
                new cn.jia.core.security.FixedTenantAdmissionPolicy(OWNER.tenantId(),OWNER.clientId())));
        specificationMapper=spy(session.getMapper(CapabilityQuoteSpecMapper.class));
        specifications=new PublishedCapabilityQuoteSpecs(specificationMapper);
        service.capabilitySpecifications(specifications);
        publishSpecifications(session);
        catalogues=mock(AgentTaskExecutionGrantService.class);
        when(catalogues.snapshotTaskInputsWithinLockedTask(OWNER,"task")).thenReturn(new AgentTaskExecutionGrantService.InputCatalogue(
                "0".repeat(64),List.of(new AgentTaskExecutionGrantService.AuthorizedInput("f-text",1,"INPUT","text/plain",1000,"a".repeat(64)),
                new AgentTaskExecutionGrantService.AuthorizedInput("f-doc",3,"INPUT","application/pdf",2000,"b".repeat(64)))));
        @SuppressWarnings("unchecked") ObjectProvider<AgentTaskExecutionGrantService> provider=mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(catalogues);service.scopeDependencies(provider,roots);
        authenticate();tx.execute(s->service.captureOnCreate(OWNER,"task","Title",null));
    }

    private void publishSpecifications(SqlSessionTemplate session) throws Exception {
        var authority=mock(PositionAuthority.class);
        when(authority.withSkillManagementAuthority(org.mockito.ArgumentMatchers.eq(publisherScope),org.mockito.ArgumentMatchers.eq(publisherGrant),org.mockito.ArgumentMatchers.any()))
                .thenAnswer(i->tx.execute(status->i.<java.util.function.Supplier<?>>getArgument(2).get()));
        @SuppressWarnings("unchecked") ObjectProvider<SkillPackages> packageProvider=mock(ObjectProvider.class);
        when(packageProvider.getIfUnique()).thenReturn(new SkillPackages(java.nio.file.Files.createTempDirectory(packageScratch,"scope-packages-")));
        publisher=new SkillPackagePublicationService(session.getMapper(SkillCatalogMapper.class),packageProvider,authority,
                new CapabilityQuotePublication(session.getMapper(CapabilityQuoteSpecMapper.class)));
        var pack=new cn.jia.agent.config.skill.skillseed.PlatformSkillPackageCatalog().requirePackage("spv_repo_inspector_1_0_0");var product=pack.product();
        var declared=new ArrayList<CapabilityQuoteSpec>();
        for(var entry:List.of(List.of("text.summary","words","unit/words"),List.of("visual.asset","count","unit/items"),List.of("document.extract","count","unit/items"))) {
            declared.add(new CapabilityQuoteSpec(CapabilityQuoteSpec.SCHEMA,entry.get(0),"1",
                    Map.of("deliverables."+entry.get(1),new CapabilityQuoteSpec.Field(ConfirmedScope.ValueType.INTEGER,entry.get(2),true,"1","10000",Set.of(),null)),
                    List.of(new CapabilityQuoteSpec.CostDimension("size",CapabilityQuoteSpec.Source.DELIVERABLE,entry.get(1),ConfirmedScope.ValueType.INTEGER,entry.get(2),null,Set.of())),
                    List.of(new CapabilityQuoteSpec.Bucket("all",Map.of("size",new CapabilityQuoteSpec.Range("1","10001",Set.of()))))));
        }
        publisher.publish(publisherScope,publisherGrant,new SkillPackagePublicationService.Publish("fixture","fixture-v1",product.name(),product.description(),
                product.skillKey(),product.skillVersion(),0,"NONE","[]",HexFormat.of().formatHex(product.packageSha256()),null,0,null,false,declared),pack.bytes());
    }

    @AfterEach void cleanup() {
        clearIdentity();
        if (database!=null && database.matches("cyf_scope_[0-9a-f]{32}")) admin.execute("DROP DATABASE `"+database+"`");
    }
    private static void authenticate() {
        var context=new EsContext();context.setTenantId(OWNER.tenantId());context.setJiacn("owner");context.setClientId("client");EsContextHolder.setContext(context);
        var token=new JwtAuthenticationToken(Jwt.withTokenValue("fixture").header("alg","none")
                .claim("jiacn","owner").claim("client_id","client").claim("tenant_id","0").build(),List.of());
        SecurityContextHolder.getContext().setAuthentication(token);
    }
    private static void clearIdentity() {SecurityContextHolder.clearContext();EsContextHolder.clearContext();}
    private static AgentTaskRequirementSnapshotService.ConfirmScopeCommand command(String capability,String key,String unit,String value,List<String> refs) {
        var item=new ConfirmedScope.WorkItem("w1",capability,"1",Map.of(),
                Map.of(key,new ConfirmedScope.Scalar(ConfirmedScope.ValueType.INTEGER,unit,value)),refs,List.of());
        return new AgentTaskRequirementSnapshotService.ConfirmScopeCommand("Title",null,
                new ConfirmedScope.Payload(ConfirmedScope.VERSION,List.of(item),"已确认的交付约定🚀"));
    }
    private static AgentTaskRequirementSnapshotService.ConfirmScopeCommand text() {
        return command("text.summary","words","unit/words","500",List.of("f-text@1"));
    }
    private AgentTaskRequirementSnapshotService.Snapshot confirm() {return service.confirmScope(OWNER,"task",0,"confirm",text());}
    private long version() {return jdbc.queryForObject("SELECT task_version FROM agent_task_meta WHERE owner_jiacn='owner'",Long.class);}
    private int snapshots() {return jdbc.queryForObject("SELECT COUNT(*) FROM agent_task_requirement_snapshot",Integer.class);}
    private void removeScopeColumns() {
        for (String table:TABLES) jdbc.execute("ALTER TABLE "+table+" "+String.join(", ",SCOPE_COLUMNS.stream().map(n->"DROP COLUMN "+n).toList()));
    }
    private int scopeColumnCount(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name=? "
                +"AND column_name IN ('scope_schema','scope_json','scope_sha256','scope_input_sha256','scope_confirmed_at')",Integer.class,table);
    }

    @Test void oldRowsSurviveMigrationAndRestartWithoutFabricatedConfirmation() {
        var original=service.read(OWNER,"task",1);removeScopeColumns();
        var before=jdbc.queryForList("SELECT * FROM agent_task_requirement_snapshot");
        new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet();
        new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet();
        assertEquals(original,service.read(OWNER,"task",1));
        assertNull(service.readCurrent(OWNER,"task").confirmedScope());assertEquals(0,version());
        var after=jdbc.queryForList("SELECT * FROM agent_task_requirement_snapshot");
        for (String name:SCOPE_COLUMNS) assertNull(after.getFirst().remove(name));
        assertEquals(before,after);
        for (String table:TABLES) assertEquals(5,scopeColumnCount(table));
    }

    @Test void explicitSqlMigrationPreservesOldSnapshotAndInitializerCanResume() throws Exception {
        var original=service.read(OWNER,"task",1);removeScopeColumns();
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new ClassPathResource("db/agent-task-confirmed-scope-v1.sql"))
                .execute(Objects.requireNonNull(jdbc.getDataSource()));
        new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet();
        assertEquals(original,service.read(OWNER,"task",1));
        assertNull(service.readCurrent(OWNER,"task").confirmedScope());
        assertEquals(2,confirm().revision());assertEquals(1,version());
    }

    @Test void existingCurrentDriftStopsBothTableMigrationsThenPartialValidSchemaResumes() {
        removeScopeColumns();
        jdbc.execute("ALTER TABLE agent_task_current_requirement ADD COLUMN scope_schema VARCHAR(12) NULL");
        assertThrows(IllegalStateException.class,()->new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet());
        assertEquals(0,scopeColumnCount(TABLES.getFirst()));assertEquals(1,scopeColumnCount(TABLES.getLast()));
        jdbc.execute("ALTER TABLE agent_task_current_requirement DROP COLUMN scope_schema, ADD COLUMN scope_json JSON NULL");
        jdbc.execute("ALTER TABLE agent_task_requirement_snapshot ADD COLUMN scope_json JSON NULL");
        new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet();
        assertNotNull(confirm().confirmedScope());
        new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet();
        assertEquals(confirm(),service.read(OWNER,"task",2));
    }

    @Test void currentBaseDriftCannotPartiallyMigrateSnapshot() {
        removeScopeColumns();jdbc.execute("ALTER TABLE agent_task_current_requirement MODIFY title VARCHAR(100) COLLATE utf8mb4_0900_bin NOT NULL");
        assertThrows(IllegalStateException.class,()->new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet());
        assertEquals(0,scopeColumnCount(TABLES.getFirst()));assertEquals(0,scopeColumnCount(TABLES.getLast()));
    }

    @Test void nativeJsonRoundTripsThreeBusinessShapesWithoutRewritingHistory() {
        var commands=List.of(text(),command("visual.asset","count","unit/items","2",List.of()),
                command("document.extract","count","unit/items","1",List.of("f-doc@3")));
        for(int i=0;i<commands.size();i++) {
            var row=service.confirmScope(OWNER,"task",i,"shape_"+i,commands.get(i));
            assertEquals(row,service.read(OWNER,"task",i+2));
            assertEquals(row.confirmedScope(),service.readCurrent(OWNER,"task").confirmedScope());
            assertEquals(row,service.confirmScope(OWNER,"task",i,"shape_"+i,commands.get(i)));
        }
        assertEquals(3,version());assertEquals(4,snapshots());
        assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM agent_task_requirement_snapshot WHERE JSON_VALID(scope_json)=1",Integer.class));
        assertNull(service.read(OWNER,"task",1).confirmedScope());
        assertThrows(IllegalStateException.class,this::confirm);
    }

    @Test void outerRollbackUndoesSnapshotCurrentAndVersionWithActualMapper() {
        assertThrows(IllegalStateException.class,()->tx.execute(s->{confirm();throw new IllegalStateException("abort outer transaction");}));
        assertEquals(0,version());assertEquals(1,snapshots());assertNull(service.readCurrent(OWNER,"task").confirmedScope());
        assertEquals(2,confirm().revision());assertEquals(1,version());
    }

    @Test void failureOnFinalVersionWriteRollsBackBothScopeWrites() {
        jdbc.execute("CREATE TRIGGER reject_scope_version BEFORE UPDATE ON agent_task_meta FOR EACH ROW "
                +"SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture_version_failure'");
        try {
            assertThrows(org.springframework.dao.DataAccessException.class,this::confirm);
            assertEquals(0,version());assertEquals(1,snapshots());
            assertNull(service.readCurrent(OWNER,"task").confirmedScope());
        } finally {jdbc.execute("DROP TRIGGER reject_scope_version");}
        assertEquals(2,confirm().revision());assertEquals(1,version());
    }

    @Test void fundedReplayReturnsOriginalButNewConfirmationCannotWrite() {
        var row=confirm();jdbc.update("INSERT INTO agent_task_funding VALUES ('0','client','owner','task')");
        assertEquals(row,confirm());
        assertThrows(IllegalStateException.class,()->service.confirmScope(OWNER,"task",1,"new",text()));
        assertEquals(1,version());assertEquals(2,snapshots());
        verify(catalogues,times(1)).snapshotTaskInputsWithinLockedTask(OWNER,"task");
    }

    @Test void installedBindingsBatchUsesRealApprovedVersionJoinsAndExactDomainKeys() {
        var requested=new ArrayList<String>();requested.add("fixture-v1");
        tx.execute(status->{
            for(int i=0;i<128;i++) {
                String version="batch-"+i;requested.add(version);
                jdbc.update("""
                    INSERT INTO agent_skill_product_version(product_version_id,product_id,version_sequence,skill_key,skill_version,
                      price_wen,package_sha256,package_size,approved_permissions_manifest,approved_permissions_sha256,
                      deployment_restriction,review_status,tenant_id,client_id,create_time)
                    SELECT ?,product_id,?,skill_key,?,price_wen,package_sha256,package_size,approved_permissions_manifest,
                      approved_permissions_sha256,deployment_restriction,review_status,tenant_id,client_id,create_time
                    FROM agent_skill_product_version WHERE product_version_id='fixture-v1'
                    """,version,1000+i,version);
                jdbc.update("""
                    INSERT INTO agent_skill_quote_spec_binding(tenant_id,client_id,product_version_id,capability_id,capability_version,semantic_sha)
                    SELECT tenant_id,client_id,?,capability_id,capability_version,semantic_sha
                    FROM agent_skill_quote_spec_binding WHERE product_version_id='fixture-v1'
                    """,version);
            }
            return null;
        });
        requested.add("fixture-v1");clearInvocations(specificationMapper);
        var result=specifications.bindingsForVersions("0","client",requested);
        assertEquals(129,result.size());assertTrue(result.values().stream().allMatch(bindings->bindings.size()==3));
        verify(specificationMapper,times(2)).forApprovedVersions(org.mockito.ArgumentMatchers.eq("0"),org.mockito.ArgumentMatchers.eq("client"),org.mockito.ArgumentMatchers.anyList());
        assertTrue(specifications.bindingsForVersion("0","Client","fixture-v1").isEmpty());
        assertTrue(specifications.bindingsForVersion("other","client","fixture-v1").isEmpty());
        assertTrue(specifications.bindingsForVersion("0","client","fixture-v1 ").isEmpty());
        assertTrue(specifications.bindingsForVersion("0","client","Fixture-v1").isEmpty());
        jdbc.update("UPDATE agent_skill_product_version SET review_status='PENDING' WHERE product_version_id='batch-0'");
        assertTrue(specifications.bindingsForVersion("0","client","batch-0").isEmpty());
        publisher.withdrawQuoteSpec(publisherScope,publisherGrant,new SkillPackagePublicationService.WithdrawQuoteSpec("text.summary","1"));
        assertEquals(2,specifications.bindingsForVersion("0","client","fixture-v1").size());
        jdbc.update("UPDATE agent_capability_quote_spec SET spec_json=JSON_SET(spec_json,'$.version','2') WHERE capability_id='text.summary'");
        assertEquals(503,assertThrows(SkillMarketplaceException.class,()->specifications.bindingsForVersion("0","client","fixture-v1")).status(),"withdrawn corruption is not missing cost data");
    }
    @Test void scopeConfirmationRequiresPublishedBindingAndValidDeclaredFields() {
        var invalid=command("text.summary","words","unit/words","10001",List.of("f-text@1"));
        assertEquals(400,assertThrows(SkillMarketplaceException.class,()->service.confirmScope(OWNER,"task",0,"bad",invalid)).status());
        jdbc.update("DELETE FROM agent_skill_quote_spec_binding WHERE capability_id='text.summary'");
        assertEquals(409,assertThrows(SkillMarketplaceException.class,this::confirm).status());
        assertEquals(0,version());assertEquals(1,snapshots());assertNull(service.readCurrent(OWNER,"task").confirmedScope());
    }
    @Test void authorizedWithdrawalStopsNewConfirmationsWithoutRewritingConfirmedHistory() {
        var original=confirm();var withdrawal=new SkillPackagePublicationService.WithdrawQuoteSpec("text.summary","1");
        assertEquals("WITHDRAWN",publisher.withdrawQuoteSpec(publisherScope,publisherGrant,withdrawal).disposition());
        assertEquals("RECORDED",publisher.withdrawQuoteSpec(publisherScope,publisherGrant,withdrawal).disposition());
        assertEquals(original,confirm());assertEquals(original,service.read(OWNER,"task",2));
        assertEquals(409,assertThrows(SkillMarketplaceException.class,()->service.confirmScope(OWNER,"task",1,"new",text())).status());
        assertEquals(1,version());assertEquals(2,snapshots());
        assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM agent_skill_quote_spec_binding",Integer.class));
    }
    @Test void publishedScopeConsumerRejectsCorruptSemanticsAndCrossClientKeys() {
        var key=new CapabilityQuoteSpecMapper.SpecKey("text.summary","1");
        assertEquals(1,specifications.readActive("0","client",List.of(key,key)).size());
        assertEquals(409,assertThrows(SkillMarketplaceException.class,()->specifications.readActive("0","Client",List.of(key))).status());
        assertEquals(409,assertThrows(SkillMarketplaceException.class,()->specifications.readActive("other","client",List.of(key))).status());
        jdbc.update("UPDATE agent_capability_quote_spec SET spec_json=JSON_SET(spec_json,'$.version','2') WHERE capability_id='text.summary'");
        assertEquals(503,assertThrows(SkillMarketplaceException.class,this::confirm).status());
        assertEquals(0,version());assertEquals(1,snapshots());
    }
    @Test void withdrawalWaitsForTheRealConfirmedSpecificationShareLock() throws Exception {
        var written=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var confirmation=pool.submit(()->{authenticate();try{return tx.execute(s->{var row=confirm();written.countDown();await(release);return row;});}finally{clearIdentity();}});
            Future<SkillPackagePublicationService.QuoteSpecWithdrawalReceipt> withdrawal=null;
            try {
                assertTrue(written.await(10,TimeUnit.SECONDS));
                withdrawal=pool.submit(()->publisher.withdrawQuoteSpec(publisherScope,publisherGrant,new SkillPackagePublicationService.WithdrawQuoteSpec("text.summary","1")));
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);boolean waiting=false;
                while(System.nanoTime()<deadline) {
                    int locks=jdbc.queryForObject("SELECT COUNT(*) FROM performance_schema.data_lock_waits w JOIN performance_schema.data_locks l "
                            +"ON w.REQUESTING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID AND w.ENGINE=l.ENGINE WHERE l.OBJECT_SCHEMA=? AND l.OBJECT_NAME='agent_capability_quote_spec'",Integer.class,database);
                    if(locks>0){waiting=true;break;}if(withdrawal.isDone())break;Thread.sleep(20);
                }
                assertTrue(waiting,"Observe an actual MySQL wait, not only an unfinished future");
            } finally {release.countDown();}
            assertNotNull(withdrawal);var original=confirmation.get(10,TimeUnit.SECONDS);
            assertEquals("WITHDRAWN",withdrawal.get(10,TimeUnit.SECONDS).status());assertEquals(original,confirm());
        }
        assertEquals(1,version());assertEquals(2,snapshots());
    }

    @Test void mapperVersionCasIsExactEvenUnderCaseInsensitiveRootCollation() {
        tx.executeWithoutResult(s->{
            assertEquals(0,roots.advanceRequirementVersionInOwnerScope("0","Client","owner","task",0));
            assertEquals(0,roots.advanceRequirementVersionInOwnerScope("0","client","Owner","task",0));
            assertEquals(0,roots.advanceRequirementVersionInOwnerScope("0","client","owner","Task",0));
            assertEquals(0,roots.advanceRequirementVersionInOwnerScope("0","client","owner","task",1));
        });
        assertEquals(0,version());assertEquals(1,confirm().confirmedScope().requirementRevision()-1);
    }

    @Test void concurrentReplayWaitsForRootCommitThenReturnsSameSnapshot() throws Exception {
        var written=new CountDownLatch(1);var release=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->{
                authenticate();
                try {return tx.execute(s->{var row=confirm();written.countDown();await(release);return row;});}
                finally {clearIdentity();}
            });
            Future<AgentTaskRequirementSnapshotService.Snapshot> second=null;
            try {
                assertTrue(written.await(10,TimeUnit.SECONDS));
                second=pool.submit(()->{authenticate();try{return confirm();}finally{clearIdentity();}});
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);boolean waiting=false;
                while(System.nanoTime()<deadline) {
                    int locks=jdbc.queryForObject("SELECT COUNT(*) FROM performance_schema.data_lock_waits w "
                            +"JOIN performance_schema.data_locks l ON w.REQUESTING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID "
                            +"AND w.ENGINE=l.ENGINE WHERE l.OBJECT_SCHEMA=? AND l.OBJECT_NAME='agent_task_meta'",Integer.class,database);
                    if(locks>0) {waiting=true;break;}
                    if(second.isDone()) break;
                    Thread.sleep(20);
                }
                assertTrue(waiting,"Second connection must be observed waiting on the real task-root lock");
            } finally {release.countDown();}
            assertNotNull(second);assertEquals(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS));
        }
        assertEquals(1,version());assertEquals(2,snapshots());
        verify(catalogues,times(1)).snapshotTaskInputsWithinLockedTask(OWNER,"task");
    }
    private static void await(CountDownLatch latch) {
        try {if(!latch.await(15,TimeUnit.SECONDS))throw new IllegalStateException("fixture latch timed out");}
        catch(InterruptedException failure){Thread.currentThread().interrupt();throw new IllegalStateException(failure);}
    }
    // Native MySQL scope/current/version/receipt writes; the input-link and task-summary ports
    // below have explicit JDBC fixtures, not production uploads, JWTs or Provider samples.
    private record EditFixture(cn.jia.agent.service.AgentTaskRequirementEditService edits,
            org.springframework.test.web.servlet.MockMvc mvc,cn.jia.task.service.TaskService plans) { }
    private EditFixture editFixture() throws Exception {
        // Legacy snapshot digests bind task identity. Create a genuine numeric-task
        // snapshot rather than changing the identity of an already signed fixture row.
        for(String table:List.of("agent_task_current_requirement","agent_task_requirement_snapshot"))
            jdbc.update("DELETE FROM "+table+" WHERE task_id='task'");
        jdbc.update("UPDATE agent_task_meta SET task_id='1' WHERE task_id='task'");
        tx.execute(s->service.captureOnCreate(OWNER,"1","Title",null));
        jdbc.execute(new ClassPathResource("db/agent-task-requirement-edit-operation-v1.sql").getContentAsString(StandardCharsets.UTF_8));
        jdbc.execute("CREATE TABLE fixture_edit_link(file_id VARCHAR(100),file_version INT) ENGINE=InnoDB");
        jdbc.execute("CREATE TABLE fixture_edit_summary(title VARCHAR(200),body TEXT) ENGINE=InnoDB");
        jdbc.update("INSERT INTO fixture_edit_link VALUES ('f-text',1)");jdbc.update("INSERT INTO fixture_edit_summary VALUES ('Title',NULL)");
        var links=mock(cn.jia.agent.service.PersonalWorkspaceTaskLinkService.class);
        when(links.list(any(),eq("1"),isNull())).thenAnswer(i->new cn.jia.agent.service.PersonalWorkspaceTaskLinkService.LinkListView(
                jdbc.query("SELECT file_id,file_version FROM fixture_edit_link",(r,n)->new cn.jia.agent.service.PersonalWorkspaceTaskLinkService.LinkView(
                        r.getString(1),"1",r.getString(1),r.getInt(2),"INPUT","ACTIVE",1,1)),null));
        when(links.detach(any(),eq("1"),anyString(),anyString(),anyString())).thenAnswer(i->{jdbc.update("DELETE FROM fixture_edit_link WHERE file_id=?",(String)i.getArgument(2));return null;});
        when(links.create(any(),eq("1"),any())).thenAnswer(i->{var c=i.<cn.jia.agent.service.PersonalWorkspaceTaskLinkService.CreateCommand>getArgument(2);
            jdbc.update("INSERT INTO fixture_edit_link VALUES (?,?)",c.fileId(),c.version());return null;});
        when(catalogues.snapshotTaskInputsWithinLockedTask(OWNER,"1")).thenAnswer(i->{
            var inputs=jdbc.query("SELECT file_id,file_version FROM fixture_edit_link ORDER BY file_id",(r,n)->
                    new AgentTaskExecutionGrantService.AuthorizedInput(r.getString(1),r.getInt(2),"INPUT","text/plain",1000,"a".repeat(64)));
            String digest=cn.jia.core.util.CanonicalValueEncoding.digest(inputs.stream().map(v->Map.of("file",v.fileId(),"version",Integer.toString(v.version()))).toList());
            return new AgentTaskExecutionGrantService.InputCatalogue(digest,inputs);
        });
        var plans=mock(cn.jia.task.service.TaskService.class);
        when(plans.updateSummaryInOwnerScope(eq("0"),eq("client"),eq("owner"),eq(1L),anyString(),anyString()))
                .thenAnswer(i->jdbc.update("UPDATE fixture_edit_summary SET title=?,body=?",(String)i.getArgument(4),(String)i.getArgument(5))==1);
        @SuppressWarnings("unchecked") ObjectProvider<cn.jia.task.service.TaskService> provider=mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(plans);
        var edits=new AgentTaskRequirementEditServiceImpl(new AgentTaskMutationTransactionImpl(roots,new DataSourceTransactionManager(jdbc.getDataSource())),
                service,links,roots,provider,jdbc);
        edits.scopeOptions(specifications);
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new cn.jia.agent.api.AgentTaskRequirementEditController(edits))
                .setControllerAdvice(new cn.jia.core.config.ApiEnvelopeAdvice(),new cn.jia.core.config.ApiRequestEnvelopeAdvice(),new cn.jia.core.config.ExceptionHandlerAdvice())
                .addFilters(new cn.jia.core.filter.RequestIdFilter()).build();
        return new EditFixture(edits,mvc,plans);
    }
    private cn.jia.agent.service.AgentTaskRequirementEditService.Command editCommand(long version,long revision,String value,String file,int fileVersion) {
        var payload=command("text.summary","words","unit/words",value,List.of(file+"@"+fileVersion)).payload();
        return new cn.jia.agent.service.AgentTaskRequirementEditService.Command(version,revision,"Title","Body",
                List.of(new cn.jia.agent.service.AgentTaskRequirementEditService.Attachment(file,fileVersion)),payload);
    }
    private org.springframework.test.web.servlet.ResultActions putScope(EditFixture f,String key,
            cn.jia.agent.service.AgentTaskRequirementEditService.Command c) throws Exception {
        var data=new LinkedHashMap<String,Object>();data.put("expectedTaskVersion",Long.toString(c.expectedTaskVersion()));
        data.put("expectedRequirementRevision",Long.toString(c.expectedRequirementRevision()));data.put("title",c.title());
        data.put("description",c.description());data.put("attachments",c.attachments());if(c.scopeConfirmation()!=null)data.put("scopeConfirmation",c.scopeConfirmation());
        String body=new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("protocolVersion",1,"requestId","scope-edit","data",data));
        return f.mvc().perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/agent/tasks/1/requirements/edit")
                .principal(SecurityContextHolder.getContext().getAuthentication()).header("Idempotency-Key",key)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body));
    }
    @Test void actualEditDiscoveryUsesPublishedDomainSpecificationsAndDoesNotGrantExecution() throws Exception {
        var f=editFixture();
        f.mvc().perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/tasks/1/requirements/edit")
                .param("includeScopeOptions","true").principal(SecurityContextHolder.getContext().getAuthentication()))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.scopeOptions.length()").value(3))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.scopeOptions[0].fields").isMap())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.scopeOptions[0].buckets").doesNotExist());
        assertEquals(0,version());assertEquals(1,snapshots());
        assertTrue(specifications.requirementOptions("0","foreign").isEmpty());
        assertTrue(specifications.requirementOptions("0","client ").isEmpty());
        jdbc.update("UPDATE agent_skill_product_version SET review_status='PENDING'");
        assertTrue(f.edits().readForScope(OWNER,"1").scopeOptions().isEmpty());
        jdbc.update("UPDATE agent_skill_product_version SET review_status='APPROVED'");
        jdbc.update("UPDATE agent_capability_quote_spec SET status='WITHDRAWN' WHERE capability_id='text.summary'");
        assertEquals(2,f.edits().readForScope(OWNER,"1").scopeOptions().size());
        jdbc.update("UPDATE agent_capability_quote_spec SET spec_json=JSON_SET(spec_json,'$.version','2') WHERE capability_id='visual.asset'");
        assertThrows(cn.jia.agent.skill.SkillMarketplaceException.class,()->f.edits().readForScope(OWNER,"1"));
        jdbc.update("INSERT INTO agent_task_funding VALUES ('0','client','owner','1')");
        assertThrows(cn.jia.agent.service.AgentTaskRequirementEditService.Failure.class,()->f.edits().readForScope(OWNER,"1"));
    }
    @Test void actualEditHttpConfirmsNewCatalogueAndReplaysOneOriginalScope() throws Exception {
        var f=editFixture();var command=editCommand(0,1,"800","f-doc",3);
        putScope(f,"scope-edit",command).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.taskVersion").value("1"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.confirmedScope.workItems[0].inputRefs[0]").value("f-doc@3"));
        var confirmed=service.readCurrent(OWNER,"1").confirmedScope();assertNotNull(confirmed);
        assertEquals(command.scopeConfirmation().digest(tx.execute(s->catalogues.snapshotTaskInputsWithinLockedTask(OWNER,"1").digest())),confirmed.scopeSha256());
        assertEquals(1,version());assertEquals(2,snapshots());
        putScope(f,"scope-edit",command).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        assertEquals(command.scopeConfirmation(),f.edits().readSaved(OWNER,"1","scope-edit").confirmedScope());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM agent_task_requirement_edit_operation",Integer.class));assertEquals(1,version());
        putScope(f,"scope-edit",editCommand(0,1,"900","f-doc",3)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
        var same=editCommand(1,2,"800","f-doc",3);
        assertEquals("1",f.edits().save(OWNER,"1","same-scope",same).taskVersion());assertEquals(2,snapshots());
        var plain=new cn.jia.agent.service.AgentTaskRequirementEditService.Command(1,2,"Changed","Changed body",same.attachments());
        assertNull(f.edits().save(OWNER,"1","plain-edit",plain).confirmedScope());assertEquals(2,version());
        assertEquals(confirmed,service.read(OWNER,"1",2).confirmedScope(),"Historical confirmed scope is not erased");
        assertThrows(cn.jia.agent.service.AgentTaskRequirementEditService.Failure.class,()->f.edits().readSaved(OWNER,"1","scope-edit"));
    }
    @Test void scopedEditFailureAfterConfirmationRollsBackCatalogueSnapshotVersionAndReceipt() throws Exception {
        var f=editFixture();when(f.plans().updateSummaryInOwnerScope(anyString(),anyString(),anyString(),anyLong(),anyString(),anyString())).thenReturn(false);
        putScope(f,"scope-fail",editCommand(0,1,"800","f-doc",3)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable());
        assertEquals(0,version());assertEquals(1,snapshots());assertNull(service.readCurrent(OWNER,"1").confirmedScope());
        assertEquals("f-text",jdbc.queryForObject("SELECT file_id FROM fixture_edit_link",String.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM agent_task_requirement_edit_operation",Integer.class));
    }
    @Test void scopedEditRejectsInvalidSpecificationForeignInputsIdentityAndFundedTasks() throws Exception {
        var f=editFixture();
        putScope(f,"invalid-parameter",editCommand(0,1,"10001","f-doc",3)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        var command=editCommand(0,1,"800","f-text",1);
        var foreign=new cn.jia.agent.service.AgentTaskRequirementEditService.Command(0,1,"Title","Body",command.attachments(),
                command("text.summary","words","unit/words","800",List.of("foreign@1")).payload());
        putScope(f,"foreign-input",foreign).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
        var unknown=new cn.jia.agent.service.AgentTaskRequirementEditService.Command(0,1,"Title","Body",command.attachments(),
                command("unknown","words","unit/words","800",List.of("f-text@1")).payload());
        putScope(f,"unknown-spec",unknown).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
        EsContextHolder.getContext().setJiacn("other");
        putScope(f,"wrong-actor",command).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());authenticate();
        assertThrows(cn.jia.agent.exception.AgentTaskCollaborationException.class,()->f.edits().save(
                new AgentTaskExecutionGrantService.Scope("0","client","other"),"1","foreign-owner",command));
        jdbc.update("INSERT INTO agent_task_funding VALUES ('0','client','owner','1')");
        putScope(f,"funded",command).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isConflict());
        assertEquals(0,version());assertEquals(1,snapshots());assertNull(service.readCurrent(OWNER,"1").confirmedScope());
        assertEquals("f-text",jdbc.queryForObject("SELECT file_id FROM fixture_edit_link",String.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM agent_task_requirement_edit_operation",Integer.class));
    }
    @Test void scopedEditReceiptContentIsBoundAndConcurrentReplayCommitsOnce() throws Exception {
        var f=editFixture();var command=editCommand(0,1,"800","f-text",1);
        var pool=Executors.newFixedThreadPool(2);
        try {
            Callable<cn.jia.agent.service.AgentTaskRequirementEditService.View> call=()->{authenticate();try{return f.edits().save(OWNER,"1","parallel-scope",command);}finally{clearIdentity();}};
            var a=pool.submit(call);var b=pool.submit(call);assertEquals(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));
        } finally {pool.shutdownNow();}
        assertEquals(1,version());assertEquals(2,snapshots());
        jdbc.update("UPDATE agent_task_requirement_edit_operation SET result_sha256=?","b".repeat(64));
        assertThrows(cn.jia.agent.service.AgentTaskRequirementEditService.Failure.class,()->f.edits().readSaved(OWNER,"1","parallel-scope"));
    }

}
