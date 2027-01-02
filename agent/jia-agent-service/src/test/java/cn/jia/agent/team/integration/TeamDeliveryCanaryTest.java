package cn.jia.agent.team.integration;

import cn.jia.agent.api.AgentTaskCancellationController;
import cn.jia.agent.api.AgentTaskDeliverableController;
import cn.jia.agent.config.TeamPlanSchemaInitializer;
import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.mapper.*;
import cn.jia.agent.security.*;
import cn.jia.agent.service.recommendation.RecommendationHttpTestWiring;
import cn.jia.agent.service.recommendation.RecommendationMaterials;
import cn.jia.agent.service.recommendation.QuoteHttpTestWiring;
import cn.jia.agent.api.IndependentTaskQuoteController;
import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.mapper.skill.SkillCatalogMapper;
import cn.jia.agent.mapper.skill.SkillInstallationMapper;
import cn.jia.agent.mapper.skill.CapabilityQuoteSpecMapper;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.hosting.HostingRentOwnerResolver;
import cn.jia.agent.skill.SkillAgentVersions;
import cn.jia.agent.skill.PublishedCapabilityQuoteSpecs;
import cn.jia.agent.skill.SkillRelationshipAuthorizations;
import cn.jia.economy.mapper.SkillTradeMapper;
import cn.jia.economy.service.impl.SkillTradeServiceImpl;
import cn.jia.agent.skill.InstalledPurposeHttpFixture;
import cn.jia.agent.service.*;
import cn.jia.agent.service.funding.PersistedFundedBountyLegacyGuard;
import cn.jia.agent.service.impl.*;
import cn.jia.agent.service.impl.AgentLegacyTaskCompatibilityService;
import cn.jia.agent.service.impl.AgentTaskMutationTransactionImpl;
import cn.jia.agent.service.impl.team.close.TeamClose;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.*;
import cn.jia.agent.service.impl.team.nativeexec.TeamNativeService;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.agent.team.*;
import cn.jia.chat.api.AgentTaskDeliveryReviewController;
import cn.jia.chat.service.*;
import cn.jia.core.config.*;
import cn.jia.core.filter.RequestIdFilter;
import cn.jia.economy.config.*;
import cn.jia.economy.api.EconomyWalletController;
import cn.jia.economy.api.EconomyWalletService;
import cn.jia.economy.mapper.EconomyLedgerMapper;
import cn.jia.economy.mapper.EconomyTaskBillingMapper;
import cn.jia.economy.service.impl.EconomyPostingServiceImpl;
import cn.jia.economy.task.TaskBenchmarkAdmission;
import cn.jia.economy.task.TaskBillingService;
import cn.jia.economy.task.TaskQuoteBatches;
import cn.jia.economy.service.impl.TaskQuoteBatchStore;
import cn.jia.economy.service.impl.TaskBillingServiceImpl;
import cn.jia.economy.task.TeamBilling;
import cn.jia.economy.task.TeamMeterReconciliation;
import cn.jia.task.scheduling.*;
import cn.jia.user.security.*;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import jakarta.servlet.DispatcherType;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import tools.jackson.databind.ObjectMapper;

/** Loopback HTTP + owned MySQL + isolated Runtime. Synthetic accounts and offers;
 * real identity, eligibility, private storage, material grants, signing, task rows, chat, leases and ledger.
 * Only resident* cases run the real scheduler; other cases advance the clock explicitly. No external model or production credentials. */
@SuppressWarnings("unchecked")
class TeamDeliveryCanaryTest extends SkillManagementMySqlFixture {
    private static final String TENANT="t22grey",CLIENT="client",OWNER="buyer";
    private static final Path DDL=Path.of("../jia-agent-mapper/src/main/resources/db");
    private static final String HASH="e0a70f8de85fa579c4bddfb71441496941caa2ae6fd966aee3f22de2a32f7164", PAYER="authenticated-user";
    private TeamScope scope=new TeamScope(TENANT,CLIENT,OWNER,"task");
    private boolean fresh, reversePair, cancellationControl;
    private TeamScope otherOrder;
    private TaskAssigneeAuthorityServiceImpl signingAuthority;
    private String taskPath() { return "/agent/tasks/" + scope.taskId(); }
    private String initialVersion() { return fresh ? "0" : "7"; }
    private static final String CREATE="@/agent/tasks/creation-operations/v2";
    private static final String PREVIEW="preview-request-001", CONFIRM="confirm-request-001";
    private JdbcTemplate db;
    private final AtomicInteger leaseReads=new AtomicInteger(), quoteAuthorizationReads=new AtomicInteger();
    private volatile Runnable afterCandidatePage=()->{};
    private Runnable afterSingleHold;

    @org.apache.ibatis.plugin.Intercepts(@org.apache.ibatis.plugin.Signature(type=org.apache.ibatis.executor.Executor.class,
            method="update",args={org.apache.ibatis.mapping.MappedStatement.class,Object.class}))
    private record HoldObserver(Runnable afterHold) implements org.apache.ibatis.plugin.Interceptor {
        @Override public Object intercept(org.apache.ibatis.plugin.Invocation invocation) throws Throwable {
            var statement=(org.apache.ibatis.mapping.MappedStatement)invocation.getArgs()[0];
            Object result=invocation.proceed();
            if (statement.getId().equals(EconomyTaskBillingMapper.class.getName()+".markHeld") && Integer.valueOf(1).equals(result))
                afterHold.run();
            return result;
        }
    }
    private final AtomicInteger ownershipReads=new AtomicInteger(), fullRootReads=new AtomicInteger(), sharedRootReads=new AtomicInteger();
    private final AtomicInteger capabilityReads=new AtomicInteger(), runtimeReads=new AtomicInteger(), installationReads=new AtomicInteger();
    private TeamTasks tasks;
    private AgentTaskExecutionGrantService assignments;
    private TeamOperations operations;
    private TeamMandates mandates;
    private TeamStore store;
    private TeamAuthority access;
    private TeamRecovery recovery;
    private final AgentTaskEventBroker broker = mock(AgentTaskEventBroker.class);
    @org.junit.jupiter.api.io.TempDir Path httpDirectory;
    @org.junit.jupiter.api.io.TempDir Path workspaceDirectory;
    private Tomcat httpServer;
    private AnnotationConfigWebApplicationContext httpContext;
    private String origin;
    private byte[] signingKey;

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({ApiEnvelopeJsonConfig.class, ApiEnvelopeAdvice.class, ApiRequestEnvelopeAdvice.class, ExceptionHandlerAdvice.class})
    public static class HttpApp {
        @Bean org.springframework.web.multipart.support.StandardServletMultipartResolver multipartResolver(){return new org.springframework.web.multipart.support.StandardServletMultipartResolver();}
        @Bean SecurityFilterChain security(HttpSecurity http, AgentRuntimeAuthenticationService auth) throws Exception {
            return http.addFilterBefore((req,res,chain)->{if(AgentRuntimeAuthenticationFilter.selectsRuntimeCredentialLane((jakarta.servlet.http.HttpServletRequest)req))new AgentRuntimeAuthenticationFilter(auth).doFilter(req,res,chain);else chain.doFilter(req,res);},org.springframework.security.web.access.intercept.AuthorizationFilter.class).csrf(c -> c.disable()).authorizeHttpRequests(a -> a.anyRequest().authenticated())
                    .oauth2ResourceServer(o -> o.jwt(j -> {})).build();
        }
    }


    private final List<Map<String,Object>> sessions=new ArrayList<>();
    private AgentRuntimeAuthenticationService auth;
    private TeamNativeService nativeService;
    private PersonalWorkspaceExecutionService ordinaryInbox;
    private final AtomicInteger ordinaryQueueReads=new AtomicInteger();
    private TeamDispatchJob job;
    private boolean resident,exerciseRestart,shortMandate,exercisePause;
    private volatile boolean finalUpload;
    private final CountDownLatch uploadArrived=new CountDownLatch(1),continueUpload=new CountDownLatch(1);
    private ResidentQueue queue;

    private AgentTaskCancellationServiceImpl cancellation;
    private AnnotationConfigApplicationContext services;
    private AgentService details;
    private SkillAgentVersions skillVersions;
    private cn.jia.chat.handler.SkillManagementNodePeer skillPeer;
    private AgentRuntimeAuthenticationService.Receipt managedReceipt;
    private ManagedOrderSkill management;
    private ManagedOrderSkill.Provider managed,secondProvider;
    private AgentRuntimeAuthenticationService.Receipt secondReceipt;
    private long firstSkillSweep;
    private AgentTaskDeliberationOperationReadService pointReads;
    private AgentTaskRequirementSnapshotService snapshots;
    private AgentTaskBountyBootstrapOutboxServiceImpl bootstrap;
    private ChatTypedDeliberationContextService discussionContext;
    private ChatBountyBootstrapRelay discussionRelay;
    private ChatBountyBootstrapAdmissionService discussionEntry;
    private ChatDispatchAuthorityService discussionAuthority;
    private ChatDeliberationOutboxService discussionOutbox;
    private ChatDeliberationOutboxRelay sender;
    private ChatDeliberationService discussionTurns;
    private ChatActionFinalService discussionFinals;
    private ChatTaskDeliveryReviewReadService reviewReads;
    private ChatTaskDeliveryReviewService reviewDecisions;
    private AgentTaskDeliverableController deliverables;
    private final AtomicBoolean failAfterAcceptanceEvent=new AtomicBoolean();
    private final AtomicBoolean failAfterCancelEvent=new AtomicBoolean();
    private SkillExecutionService nativeCancellation;

    private ChatTypedReviewContextStore reviewContexts;
    private ChatCompletedMessageSourceService messageSources;
    private ChatTaskDispatchOriginService dispatchOrigins;
    private List<Map<String,Object>> installationEscrows=List.of();
    private AgentExternalServicePolicyService external;
    private cn.jia.agent.config.AgentTaskEventsGate events;

    // Use the real grey defaults, but never start the shared server or import its data sources.
    private static org.springframework.mock.env.MockEnvironment greyEnvironment(boolean optIn) throws Exception {
        var env=new org.springframework.mock.env.MockEnvironment();
        env.setActiveProfiles("grey");
        env.setProperty("CYF_BUSINESS_TENANT_ID",TENANT);
        env.setProperty("CYF_BUSINESS_CLIENT_ID",CLIENT);
        env.getPropertySources().addLast(new org.springframework.core.io.support.ResourcePropertySource(
                new FileSystemResource("../../starter/src/main/resources/application-grey.properties")));
        if (optIn) env.getPropertySources().addFirst(new org.springframework.core.io.support.ResourcePropertySource(
                new FileSystemResource("src/test/resources/team-delivery-canary.properties")));
        return env;
    }

    @Test void greyDefaultsDoNotOpenReviewOrTeamOrders() throws Exception {
        try (var ctx=new AnnotationConfigApplicationContext()) {
            var env=greyEnvironment(false);
            ctx.setEnvironment(env);
            ctx.getBeanFactory().registerSingleton("jdbc",mock(JdbcTemplate.class));
            ctx.getBeanFactory().registerSingleton("access",mock(TeamAccess.class));
            ctx.register(TeamChatService.class,AgentTaskDeliveryReviewController.class,TeamSupplyService.class,
                    cn.jia.agent.api.TeamSupplyController.class,Class.forName("cn.jia.GreyStartupSafetyConfiguration"));
            ctx.refresh();
            assertTrue(ctx.getBeansOfType(AgentTaskDeliveryReviewController.class).isEmpty());
            assertFalse(ctx.getBean(TeamChatService.class).ready(scope));
            assertTrue(ctx.getBeansOfType(TeamSupplyService.class).isEmpty());
            assertTrue(ctx.getBeansOfType(cn.jia.agent.api.TeamSupplyController.class).isEmpty());
            assertFalse(TeamPolicy.isolatedScope(env,scope));
        }
    }
    private boolean trio, competingTeams, notice, cancelOnly, revise, wording, dropConsumeAck;
    private String time="15:30";
    private TeamChatService chat;
    private CronSchedule definition;
    private static String sha(String text) {
        return shaBytes(text.getBytes(StandardCharsets.UTF_8));
    }
    private static String shaBytes(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {throw new AssertionError(e);}
    }
    private record Material(String slot,String text,String fileId) {
        Material(String slot,String text) { this(slot,text,"file-"+slot); }
        String filename() { return "file-"+slot+".txt"; }
        Map<String,String> selection(){return Map.of("slot",slot,"fileId",fileId(),"version","1","sha256",sha(text));}
    }
    private List<Material> uploaded;
    private List<Material> sources() {
        if (uploaded!=null) return uploaded;
        if (!notice) return List.of(new Material("brief","5月6日预告，轻便折叠水杯，预约入口见群公告，未定价。"),
                new Material("brand","不得宣称全网最低、不得许诺赠品。"));
        return List.of(new Material("base","原安排：14:00，A厅，请携带纸质书。私有标记"+baseMark),
                new Material("change","确认改到"+time+"，B厅待定，新增报名码。私有标记"+changeMark));
    }
    private final String baseMark=UUID.randomUUID().toString(), changeMark=UUID.randomUUID().toString();
    private List<String> agents(){
        return trio || competingTeams?List.of("a","b","c","d"):List.of("a","b");
    }
    private String template(){return notice?"notice:1":trio?"campaign-trio:1":"campaign:1";}
    private String slot(String x){
        return notice?(x.equals("b")?"base":"change"):Map.of("a","story","b","copy","c","faq","d","story").get(x);
    }
    private final cn.jia.chat.handler.TypedDeliberationSessionRegistry ready=new cn.jia.chat.handler.TypedDeliberationSessionRegistry();
    private DataSourceTransactionManager transactions;
    private AgentIdentityService identities;
    private cn.jia.agent.hosting.HostingRentWorkAdmission hosting;
    private AgentRuntimeDao rt;
    private boolean policyCycle, unbindWorker, raceClose;
    private final java.util.concurrent.atomic.AtomicInteger payoutAttempts = new java.util.concurrent.atomic.AtomicInteger();

    private <T> T transactional(T target, Class<T> type) {
        var factory=new org.springframework.aop.framework.ProxyFactory(target);
        if (type.isInterface()) factory.setInterfaces(type); else factory.setProxyTargetClass(true);
        var interceptor=new org.springframework.transaction.interceptor.TransactionInterceptor();
        interceptor.setTransactionManager(transactions);
        interceptor.setTransactionAttributeSource(new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource());
        factory.addAdvice(interceptor);
        return type.cast(factory.getProxy());
    }
    private static <T> T wire(T dao,Object mapper) {
        ReflectionTestUtils.setField(dao,"baseMapper",mapper);
        return dao;
    }
    private void policy(String id,boolean enabled,long revision) throws Exception {
        String path="@/agent/"+id+"/external-service-policy", owner=provider(id), subject="user-"+owner;
        String key="policy-"+id+"-"+revision;
        var body=Map.<String,Object>of("enabled",enabled,"expectedRevision",String.valueOf(revision));
        var receipt=request(path,key,body,owner,subject,200);
        assertEquals(Map.of("agentId",id,"enabled",enabled,"revision",String.valueOf(revision+1)),receipt);
        assertEquals(receipt,request(path+"/request",key,null,owner,subject,200));
        assertEquals(receipt,request(path,"",null,owner,subject,200));
    }
    private HostingRentOwnerResolver prepareRuntime(AgentIdentityService identities,AgentRuntimeDao rows,AgentIdentityRegistryDao registry,
                                AgentRuntimeV1InstallationDao installs) {
        var accounts=mock(AccountSecurityService.class);
        var directory=mock(cn.jia.user.service.UserService.class);
        auth=transactional(new AgentRuntimeAuthenticationService(rows,installs,registry,identities,accounts,events,
                new cn.jia.core.security.FixedTenantAdmissionPolicy(TENANT,CLIENT)),AgentRuntimeAuthenticationService.class);
        ready.setDiscussionChannels(auth);
        var users=new HashMap<String,Integer>();
        for(String x:agents()) {
            String id="agt_"+x.repeat(32), inst="rti_"+x.repeat(32),host="host-"+x,boot="boot-"+x,own=provider(id);
            db.update("""
                    INSERT INTO agent_runtime_v1_installation(installation_id,canonical_agent_id,manifest_version,manifest_sha256,
                     enrollment_secret_hash,enrollment_expires_at,status,tenant_id,client_id)
                    VALUES (?,?,'1',?,UNHEX(?),1,'ACTIVE',?,?)
                    """,inst,id,HASH,HASH,TENANT,CLIENT);
            var install=installs.findInScope(TENANT,CLIENT,inst);
            int user=users.computeIfAbsent(own,k->8+users.size());
            var snapshot=new AccountSecuritySnapshot(user,own,AccountState.ACTIVE,2);
            when(accounts.findUniqueByExactJiacn(own)).thenReturn(Optional.of(snapshot));
            when(accounts.findByUserId(user)).thenReturn(Optional.of(snapshot));
            when(directory.get(snapshot.userId())).thenReturn(new cn.jia.user.entity.UserEntity()
                    .setId(snapshot.userId()).setUsername("user-"+own).setJiacn(own));
            var sess=auth.issue(install,new AgentRuntimeV1SessionRequest(inst,TENANT,CLIENT,id,"1",HASH,host,boot),System.currentTimeMillis());
            var proof=auth.verify(new AgentRuntimeAuthenticationFilter.SessionHeaders(id,inst,host,boot,sess.sessionGeneration(),sess.sessionToken()));
            assertEquals(1,db.update("UPDATE agent_runtime SET status='online' WHERE tenant_id=? AND client_id=? AND agent_id=?",TENANT,CLIENT,id));
            var receipt=auth.bind("channel-"+x,proof,()->true);
            assertEquals(proof,auth.currentRegisteredProof(TENANT,CLIENT,id));
            registerDiscussion("channel-"+x,id,own,receipt);
            if(indexed && id.equals(SKILLED)) {
                if (skillPeer==null) InstalledPurposeHttpFixture.register(skillSessions,auth,"channel-"+x,receipt);
                else managedReceipt=receipt;
            }
            if(skillPeer!=null && id.equals(SECOND_AGENT)) secondReceipt=receipt;
            sessions.add(Map.of("session",sess,"receipt",receipt));
        }
        var beans=services.getBeanFactory();
        beans.registerSingleton("accounts",accounts);beans.registerSingleton("directory",directory);
        return new HostingRentOwnerResolver(beans.getBeanProvider(AccountSecurityService.class),
                beans.getBeanProvider(cn.jia.user.service.UserService.class));
    }
    private static Map<String,Object> discussionDeclaration() {
        return Map.of("schemaVersion",5,"state","READY",
                    "carrier","CHAT_MESSAGE_FINAL_SIDECAR_V5","referenceModes",List.of("NONE","AVAILABLE"),
                    "outcomeKinds",List.of("ANSWER","CLARIFY","ACTION_REQUEST","REVISION_REQUEST","SUBMISSION_REQUEST"),
                    "engine","CODEX_APP_SERVER_NATIVE_OUTPUT_SCHEMA","strictNoToolsVerified",false,"toolPolicy","read-only-constrained");
    }
    private void registerDiscussion(String channel,String id,String own,AgentRuntimeAuthenticationService.Receipt receipt) {
        var proof=auth.currentRegisteredProof(TENANT,CLIENT,id);
        var runtimeScope=proof.scope();
        var identity=auth.currentChannelIdentity(proof);
        java.util.function.Predicate<RecommendationCatalogLookup.Observation> binding=
                o->o instanceof AgentRuntimeAuthenticationService.RecommendationChannel observed && observed.issued(receipt)
                        && observed.matches(channel,TENANT,CLIENT,own,id,receipt.runtimeInstanceId());
        ready.registerObserved(channel,TENANT,own,CLIENT,id,discussionDeclaration(),
                    ()->auth.isCurrentBinding(channel,TENANT,CLIENT,own,id,receipt.runtimeInstanceId()),binding,
                    ()->auth.matchesObservedChannel(runtimeScope,identity,binding::test));
        assertTrue(ready.ready(new TaskDeliberationRuntimeLookup.Scope(TENANT,CLIENT,own,id)));
    }
    private void tick() {
        assertFalse(resident,"resident tests must not invoke job handlers");
        job.executeScheduled(new ScheduledInvocation(TENANT,definition.occurrence(System.currentTimeMillis()),1L));

    }
    private int phase(String phase) {return db.queryForObject("select count(*) from agent_team_attempt where phase=?",Integer.class,phase);}
    // Standalone delivery fixtures have one launcher. A discovery-first run must opt in separately.
    private String deliveryNode=System.getenv("CYF_GSS_NODE_BIN");
    private void poll() throws Exception { poll(false); }
    private void poll(boolean announceOnly) throws Exception {
        // The notice driver runs two isolated sessions per process, each with its own runtime root.
        if (competingTeams) {
            poll(announceOnly,sessions.subList(0,2),httpDirectory);
            // The notice driver expects a change reader in the first session of each pair.
            poll(announceOnly,List.of(sessions.get(3),sessions.get(2)),httpDirectory.resolve("other-providers"));
        } else poll(announceOnly,sessions,httpDirectory);
    }
    private void poll(boolean announceOnly,List<Map<String,Object>> providers,Path root) throws Exception {
        var p=new ProcessBuilder(deliveryNode,Path.of(System.getenv("CYF_GSS_RUNTIME_TEST_SOURCE"),
                "conf/codex-bridge/test/fixtures/team-delivery-http.mjs").toString()).redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
        try(var out=p.getOutputStream()){out.write(new ObjectMapper().writeValueAsBytes(Map.of("origin",origin,"sessions",providers,"root",root.toString(),"template",template(),"announceOnly",announceOnly,"dropConsumeAck",!announceOnly && dropConsumeAck)));}
        try {assertTrue(p.waitFor(60,TimeUnit.SECONDS)); assertEquals(0,p.exitValue());} finally {p.destroy();}
    }
    private String provider(String id) { return switch(id) {case "agt_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"->worker;case "agt_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"->lead;case "agt_dddddddddddddddddddddddddddddddd"->"owner-d";default->"owner-c";}; }
    private String worker,lead;
    private String expectedWorkerAgent="agt_"+"a".repeat(32);
    private EconomyWalletController walletReads;
    private TeamBilling money;
    private TeamBilling.Usage usage;
    private TeamMeterReconciliation meter;
    private boolean receiptRequired;
    long balance(String id){return db.queryForObject("SELECT balance_wen FROM economy_account WHERE account_id=?",Long.class,id);}

    private void setup(String lead,String worker) throws Exception {
        setup(lead,worker,new AgentTaskMetaDaoImpl());
    }
    private void setup(String lead,String worker,AgentTaskMetaDaoImpl meta) throws Exception {
        this.lead=lead; this.worker=worker;
        String dbName="team_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE "+dbName+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var source=source(dbName);
        db=new JdbcTemplate(source) {
            @Override public <T> List<T> query(String sql,org.springframework.jdbc.core.RowMapper<T> mapper,Object... args) {
                if (competingTeams && sql.contains("FROM agent_team_capability ")) capabilityReads.incrementAndGet();
                return super.query(sql,mapper,args);
            }
        };
        var initializer=new TeamPlanSchemaInitializer(db);
        initializer.afterPropertiesSet(); initializer.afterPropertiesSet();
        store=new TeamStore(db);
        String schema = Files.readString(DDL.resolve("schema.sql"));
        for (String table : List.of("agent_task_meta", "agent_task_member", "agent_task_work_item", "agent_task_event", "agent_task_artifact", "agent_runtime", "agent_persona_binding",
                "agent_identity_registry", "agent_identity_alias")) {
            int start = schema.indexOf("CREATE TABLE IF NOT EXISTS " + table + " (");
            assertTrue(start >= 0, table);
            db.execute(schema.substring(start, schema.indexOf(";\n", start)));
        }
        new cn.jia.agent.config.AgentExternalServicePolicySchemaInitializer(db).afterPropertiesSet();
        new cn.jia.agent.config.AgentRuntimeV1SchemaInitializer(db).afterPropertiesSet();
        for (String file : List.of("agent-task-requirement-snapshot-v1.sql","agent-task-current-requirement-v1.sql",
                "agent-personal-workspace-v1.sql","agent-runtime-session-fence-v1.sql","agent-task-funding-v0.sql","agent-task-execution-grant-v1.sql",
                "agent-task-bounty-bootstrap-outbox-v1.sql", "agent-task-formal-delivery-r2.sql")) {
            new ResourceDatabasePopulator(new FileSystemResource(DDL.resolve(file))).execute(source);
        }

        new ResourceDatabasePopulator(new FileSystemResource("src/main/resources/db/agent-personal-workspace-v1_11-task-links.sql"),
                new org.springframework.core.io.ClassPathResource("db/economy-v0-hosting-rent.sql")).execute(source);
        var manager = new DataSourceTransactionManager(source);
        if (fresh) {
            new ResourceDatabasePopulator(new FileSystemResource(DDL.resolve("agent-task-creation-operation-v1.sql")),
                    new FileSystemResource(DDL.resolve("agent-task-provider-cost-consent-v1.sql")),
                    new FileSystemResource(DDL.resolve("agent-task-requirement-edit-operation-v1.sql")),
                    new FileSystemResource(DDL.resolve("agent-runtime-pricing-profiles-v1.sql")),
                    new FileSystemResource(DDL.resolve("economy-v0-skill-marketplace.sql")),
                    new FileSystemResource(DDL.resolve("economy-v0-skill-application.sql")),
                    new FileSystemResource(DDL.resolve("agent-capability-quote-spec-v1.sql")),
                    new FileSystemResource(DDL.resolve("economy-skill-management-sm-c1.sql")),
                    new FileSystemResource(DDL.resolve("agent-position-skills.sql")),
                    new org.springframework.core.io.ClassPathResource("db/economy-task-quote-batch-v1.sql"),
                    new FileSystemResource("../../task/jia-task-mapper/src/test/resources/db/schema.sql"),
                    new org.springframework.core.io.ClassPathResource("db/task-scheduled-work-v1.sql"),
                    new org.springframework.core.io.ClassPathResource("db/task-cron-schedule-v1.sql")).execute(source);
            if (skillPeer!=null) new ResourceDatabasePopulator(
                    new FileSystemResource(DDL.resolve("agent-command-transport-schema.sql")),
                    new FileSystemResource(DDL.resolve("agent-selected-output-finalization-v1.sql")),
                    new org.springframework.core.io.ClassPathResource("db/economy-task-benchmark-case-v1.sql"),
                    new org.springframework.core.io.ClassPathResource("db/economy-task-benchmark-sponsorship-v1.sql"),
                    new FileSystemResource(DDL.resolve("hall-request-draft-v1.sql"))).execute(source);
            if (skillPeer!=null) {
                // Owned empty database only: same v6 queue schema as the task billing integration suite.
                var nativeSchema=new ResourceDatabasePopulator();
                for(String name:List.of("agent-personal-workspace-v1_11-executions.sql","agent-personal-workspace-v1_13-task-execution.sql",
                        "agent-personal-workspace-v1_13-task-publication.sql","agent-personal-workspace-v1_14-conversation-execution.sql",
                        "agent-personal-workspace-v1_14-conversation-output.sql","agent-personal-workspace-v1_15-conversation-lease.sql",
                        "agent-personal-workspace-v1_16-conversation-provider-start.sql","agent-skill-execution-v1.sql",
                        "agent-personal-workspace-native-v5.sql","agent-personal-workspace-native-v6.sql",
                        "agent-personal-workspace-metered-capture-v2.sql","agent-native-capture-profile-v1.sql"))
                    nativeSchema.addScript(new org.springframework.core.io.ClassPathResource("db/"+name));
                nativeSchema.execute(source);
                new cn.jia.agent.config.ControlledImageFollowupV3SchemaInitializer(db).afterPropertiesSet();
            }
            OrdinaryScopePricing.schema(source);
        } else db.update("insert into agent_task_meta(task_id,owner_jiacn,tenant_id,client_id,task_version) values('task','buyer',?,?,7)",TENANT,CLIENT);
        var config = new MybatisConfiguration(); config.setMapUnderscoreToCamelCase(true);
        if (afterSingleHold!=null) config.addInterceptor(new HoldObserver(afterSingleHold));
        if (skillPeer!=null) config.addMapper(HallRequestDraftMapper.class);
        if (fresh || competingTeams) config.addInterceptor(new InstalledPurposeHttpFixture.CompletedReads(sql->{
            String query=sql.strip().replaceAll("\\s+"," ").toLowerCase(Locale.ROOT);
            if (query.contains(" from agent_personal_workspace_execution ") && query.contains("execution_protocol_version=6"))
                ordinaryQueueReads.incrementAndGet();
            if (query.contains("order by binary i.canonical_agent_id limit")) afterCandidatePage.run();
            if (query.startsWith("select exists (select 1 from agent_task_meta ")) ownershipReads.incrementAndGet();
            if (query.startsWith("select * from agent_task_meta ")) {
                fullRootReads.incrementAndGet();
                if (query.endsWith(" for share")) sharedRootReads.incrementAndGet();
            }
            if (query.contains(" from economy_hosting_lease ")) leaseReads.incrementAndGet();
            if (query.contains(" from agent_skill_installation_authorization a join agent_skill_installation i ")
                    && query.contains("i.target_agent_id=")) quoteAuthorizationReads.incrementAndGet();
            if (query.contains(" from agent_runtime where ")) runtimeReads.incrementAndGet();
            if (query.contains(" from agent_runtime_v1_installation where ")) installationReads.incrementAndGet();
        }));
        for (Class<?> mapper : List.of(AgentTaskArtifactMapper.class, AgentTaskMetaMapper.class, AgentTaskMemberMapper.class,
                PersonalWorkspaceFileMapper.class, PersonalWorkspaceVersionMapper.class, PersonalWorkspaceOperationMapper.class,
                PersonalWorkspaceTaskFileLinkMapper.class, AgentTaskFundingMapper.class,
                AgentTaskWorkItemMapper.class, AgentTaskEventMapper.class, AgentTaskExecutionGrantMapper.class,
                AgentTaskBountyBootstrapOutboxMapper.class, AgentTaskFormalDeliveryMapper.class, AgentTaskCancellationMapper.class,
                PersonalWorkspaceExecutionMapper.class, PersonalWorkspaceExecutionInputMapper.class, PersonalWorkspaceExecutionOutputMapper.class, SkillExecutionMapper.class, AgentTaskProviderCostConsentMapper.class,
                EconomyLedgerMapper.class, EconomyTaskBillingMapper.class, ControlledImageBridgeOperationMapper.class,
                cn.jia.economy.mapper.EconomyHostingRentMapper.class, cn.jia.economy.mapper.EconomyHostingRenewalMapper.class,
                HostingRentFinishingMapper.class, AgentPersonaBindingMapper.class,cn.jia.task.mapper.ScheduledWorkMapper.class,cn.jia.economy.mapper.TaskMembershipReceiptMapper.class)) config.addMapper(mapper);
        if (fresh) {
            config.addMapper(AgentTaskCreationOperationMapper.class);
            config.addMapper(SkillManagementMapper.class);
            if (skillPeer!=null) {
                config.addMapper(AgentCommandTransportMapper.class);
                config.addMapper(AgentCommandRecoveryMapper.class);
                config.addMapper(AgentSkillInstallRecoveryMapper.class);
            }
            config.addMapper(SkillCatalogMapper.class);
            config.addMapper(SkillInstallationMapper.class);
            config.addMapper(SkillTradeMapper.class);
            config.addMapper(CapabilityQuoteSpecMapper.class);
            config.addMapper(cn.jia.economy.mapper.GroupBaselineMapper.class);
            config.addMapper(cn.jia.economy.mapper.CostRouteBindingMapper.class);
            config.addMapper(cn.jia.economy.mapper.ScopedGroupPolicyMapper.class);
            config.addMapper(cn.jia.task.mapper.TaskPlanMapper.class);
            config.addMapper(cn.jia.task.mapper.TaskItemMapper.class);
        }
        if (resident) config.addMapper(cn.jia.task.mapper.CronScheduleMapper.class);
        var global = new GlobalConfig(); global.setIdentifierGenerator(new DefaultIdentifierGenerator());
        var factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(source);
        factory.setConfiguration(config); factory.setGlobalConfig(global);
        for(var m:List.of(AgentRuntimeMapper.class,AgentIdentityRegistryMapper.class,AgentIdentityAliasMapper.class,AgentExternalServicePolicyMapper.class,AgentRuntimeV1InstallationMapper.class))config.addMapper(m);
        config.addMapper(cn.jia.economy.mapper.EconomyUsageCaptureMapper.class);
        config.addMapper(cn.jia.economy.mapper.ConfirmedSampleMapper.class);
        config.addMapper(cn.jia.economy.mapper.TaskBenchmarkMapper.class);
        config.addMapper(cn.jia.chat.deliberation.ChatDeliberationMapper.class);
        config.addMapper(cn.jia.chat.deliberation.ChatContextHistoryMapper.class);
        config.addMapper(cn.jia.chat.deliberation.ChatDispatchAuthorityMapper.class);
        config.addMapper(cn.jia.chat.mapper.ChatMessageMapper.class);
        config.addMapper(cn.jia.chat.mapper.ChatConversationMapper.class);
        config.addMapper(cn.jia.chat.mapper.AgentTaskThreadMapper.class);
        if(skillPeer!=null) config.addMapper(AgentTaskRequestMapper.class);
        var sql = new SqlSessionTemplate(factory.getObject());
        ReflectionTestUtils.setField(meta, "baseMapper", sql.getMapper(AgentTaskMetaMapper.class));
        var members = new AgentTaskMemberDaoImpl(sql.getMapper(AgentTaskMemberMapper.class));
        var work = new AgentTaskWorkItemDaoImpl(sql.getMapper(AgentTaskWorkItemMapper.class));
        var eventDao = new AgentTaskEventDaoImpl();
        ReflectionTestUtils.setField(eventDao, "baseMapper", sql.getMapper(AgentTaskEventMapper.class));
        var tx = new AgentTaskMutationTransactionImpl(meta, manager);
        var publisher = new AgentTaskEventAfterCommitPublisher(broker, manager);
        var actualEvents = new AgentTaskEventWriterImpl(eventDao, manager, publisher);
        transactions=manager;
        var grants=new AgentTaskExecutionGrantDaoImpl(sql.getMapper(AgentTaskExecutionGrantMapper.class));
        var registry=wire(new AgentIdentityRegistryDaoImpl(),sql.getMapper(AgentIdentityRegistryMapper.class));
        var aliases=wire(new AgentIdentityAliasDaoImpl(),sql.getMapper(AgentIdentityAliasMapper.class));
        var bindings=wire(new AgentPersonaBindingDaoImpl(),sql.getMapper(AgentPersonaBindingMapper.class));
        rt=wire(new AgentRuntimeDaoImpl(),sql.getMapper(AgentRuntimeMapper.class));
        var installs=wire(new AgentRuntimeV1InstallationDaoImpl(),sql.getMapper(AgentRuntimeV1InstallationMapper.class));
        identities=transactional(new AgentIdentityServiceImpl(registry,aliases,bindings),AgentIdentityService.class);
        var policyDao=new AgentExternalServicePolicyDaoImpl(sql.getMapper(AgentExternalServicePolicyMapper.class));
        var guards=new TaskAssigneeAuthorityServiceImpl(policyDao,identities,grants);
        if (reversePair) guards=signingAuthority=spy(guards);
        ReflectionTestUtils.setField(guards,"teams",store);
        var policies=new AgentExternalServicePolicyServiceImpl(policyDao,identities,meta,grants,rt);
        policies.setDeliberationRuntime(ready);
        external=transactional(policies,AgentExternalServicePolicyService.class);
        for(String x:agents()) {
            String id="agt_"+x.repeat(32), owner=provider(id);
            addOfflineIdentity(id,owner,binding(id),x);
        }
        hosting=new cn.jia.agent.hosting.HostingRentWorkAdmission(sql.getMapper(cn.jia.economy.mapper.EconomyHostingRentMapper.class),true);
        var env=greyEnvironment(true);
        if (fresh) ordinaryAdmission(env, "");
        var approvals=new ArrayList<Map<String,Object>>();
        long now=System.currentTimeMillis();
        for(String x:agents()) {
            String id="agt_"+x.repeat(32);
            var row=new HashMap<String,Object>();
            row.put("approvalId","approved-"+x); row.put("agentId",id); row.put("ownerJiacn",provider(id));
            row.put("bindingId",Long.toString(binding(id))); row.put("template",template()); row.put("slot",slot(x));
            row.put("feeRevision","fee1"); row.put("grossWen",Map.of("a","59","b","101","c","40","d","59").get(x));
            row.put("validUntilMs",Long.toString(now+3600000L)); row.put("capabilityUntilMs",Long.toString(now+7200000L));
            row.put("canRecruit",x.equals("b")); row.put("qualityScore",competingTeams && x.equals("c")?9:10); row.put("queueDepth",0);
            approvals.add(row);
            if (reversePair) {
                var other=new HashMap<>(row);
                other.put("approvalId","approved-"+x+"-other");
                other.put("slot",slot(x.equals("a")?"b":"a"));
                other.put("canRecruit",x.equals("a"));
                approvals.add(other);
            }
        }
        env.setProperty("cyf.team.supply.approvals",TeamJson.canonical(approvals));
        services=new AnnotationConfigApplicationContext();
        services.setEnvironment(env);
        var beans=services.getBeanFactory();
        beans.registerSingleton("jdbc",db);
        services.register(TeamChatService.class,Class.forName("cn.jia.GreyStartupSafetyConfiguration"));
        services.refresh();
        var policy=new TeamPolicy(env,beans.getBeanProvider(TeamBilling.class),beans.getBeanProvider(TeamPorts.Provider.class),beans.getBeanProvider(TeamBilling.Usage.class));
        var candidates=new TeamCandidates(external,guards,identities,hosting,ready,rt,store,policy);
        var chatSchema=Files.readString(Path.of("../../chat/jia-chat-service/src/mmdRegressionTest/resources/contracts/revision-chat-tables.sql"));
        for(var table:List.of("chat_conversation","chat_message")) {
            int a=chatSchema.indexOf("CREATE TABLE "+table+" (");db.execute(chatSchema.substring(a,chatSchema.indexOf(";",a)));
        }
        var bindingSchema=Files.readString(Path.of("../../chat/jia-chat-mapper/src/main/resources/db/chat-deliberation-schema.sql"));
        int begin=bindingSchema.indexOf("CREATE TABLE IF NOT EXISTS chat_bounty_binding (");db.execute(bindingSchema.substring(begin,bindingSchema.indexOf(";",begin)));
        new cn.jia.chat.config.TeamChatSchemaInitializer(db).afterPropertiesSet();
        new ResourceDatabasePopulator(new org.springframework.core.io.ClassPathResource("db/agent-task-execution-members-v1.sql")).execute(source);
        chat=services.getBean(TeamChatService.class);

        new EconomySchemaInitializer(db).afterPropertiesSet();
        if (fresh) {
            // Quote issuance writes base rows; actual single admission reads the resolved view.
            new ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource("db/economy-task-quote-preparation-v1.sql"),
                    new org.springframework.core.io.ClassPathResource("db/economy-task-quote-features-v2.sql"),
                    new org.springframework.core.io.ClassPathResource("db/economy-usage-capture.sql")).execute(source);
        }
        new ResourceDatabasePopulator(new org.springframework.core.io.ClassPathResource("db/economy-team-v2.sql")).execute(source);
        var gate=new EconomyPreviewGate(org.springframework.boot.context.properties.bind.Binder.get(env)
                .bind("economy.preview",EconomyPreviewProperties.class).get());
        var ledger=sql.getMapper(EconomyLedgerMapper.class);
        walletReads=new EconomyWalletController(gate,new EconomyWalletService(ledger,
                command->{throw new AssertionError("No issuance during wallet reads");},env,gate));
        var posting=new EconomyPostingServiceImpl(ledger,manager,gate);
        cn.jia.economy.service.EconomyPostingService payouts = !raceClose ? posting : command -> {
            if (command.journalType()==cn.jia.economy.common.EconomyJournalType.PAY_AGENT && payoutAttempts.incrementAndGet()==2) {
                // The first recipient has actually been credited inside this same task transaction.
                long credited=db.queryForObject("SELECT SUM(balance_wen) FROM economy_account WHERE purpose='EARNINGS'",Long.class);
                assertTrue(credited==96 || credited==57);
                throw new org.springframework.dao.DataIntegrityViolationException("isolated second posting fault");
            }
            return posting.post(command);
        };
        money=new cn.jia.economy.team.TeamBillingService(db,ledger,payouts,gate,new ObjectMapper());
        usage=new cn.jia.economy.team.TeamUsageService(db,gate,receiptRequired);
        meter=transactional(new cn.jia.economy.team.TeamMeterReconciliationService(db,gate),TeamMeterReconciliation.class);
        beans.registerSingleton("money",money);
        String t=TENANT,c=CLIENT,payer=PAYER,buyer=OWNER;
        db.update("INSERT INTO economy_team_fee VALUES (?,?,'fee1',500)",t,c);
        db.update("INSERT INTO economy_team_control VALUES (?,?,1,1,1,'fee1',1000000,20000000,1000000,200000000,0)",t,c);
        String account="INSERT INTO economy_account(account_id,owner_type,owner_id,purpose,currency,balance_wen,allow_negative,status,version,tenant_id,client_id,create_time,update_time) VALUES(?,?,?,?,'WEN',?,0,'ACTIVE',0,?,?,1,1)";
        db.update(account,"test-wallet","USER",payer,"AVAILABLE",2000,t,c);
        if (skillPeer!=null) {
            db.update(account,"skill-wallet","USER","user-"+provider(SKILLED),"AVAILABLE",100,t,c);
            db.update(account,"second-wallet","USER","user-"+provider(SECOND_AGENT),"AVAILABLE",100,t,c);
        }
        db.update("INSERT INTO economy_team_eligibility VALUES (?,?,'USER',?,?,0,'test-wallet','SYNTHETIC_UNRESTRICTED')",t,c,payer,buyer);
        for(String x:agents()) {
            String agent="agt_"+x.repeat(32),provider=provider(agent);
            long bindingId=binding(agent);
            db.update(account,"earn-"+agent,"AGENT",agent,"EARNINGS",0,t,c);
            db.update("INSERT INTO economy_team_eligibility VALUES (?,?,'AGENT',?,?,?,?,'SYNTHETIC_UNRESTRICTED')",t,c,agent,provider,bindingId,"earn-"+agent);
        }
        var requirements=new AgentTaskRequirementSnapshotServiceImpl(db,tx);
        ReflectionTestUtils.setField(requirements,"observations",tx);
        if (!fresh) new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(status->
                requirements.captureOnCreate(scope.owner(),scope.taskId(),"title","text"));
        var workspace=new PersonalWorkspaceDaoImpl(sql.getMapper(PersonalWorkspaceFileMapper.class),
                sql.getMapper(PersonalWorkspaceVersionMapper.class),sql.getMapper(PersonalWorkspaceOperationMapper.class));
        var links=new PersonalWorkspaceTaskLinkDaoImpl(sql.getMapper(PersonalWorkspaceTaskFileLinkMapper.class));
        var storage=new FileSystemPersonalWorkspaceStorage(workspaceDirectory.resolve("private"),32768L);
        if (!fresh) for(var src:sources()) {
            String id=src.fileId();
            var blob=storage.store(new PersonalWorkspaceStorage.Scope(TENANT,CLIENT,OWNER),src.text().getBytes(StandardCharsets.UTF_8),"text/plain");
            assertEquals(sha(src.text()),blob.sha256());
            db.update("""
                    INSERT INTO agent_personal_workspace_file(file_id,owner_jiacn,source_kind,origin_kind,display_name,media_family,
                        state,metadata_revision,latest_version,created_at,tenant_id,client_id)
                    VALUES (?,?,'UPLOAD','USER_UPLOAD',?,'TEXT','ACTIVE',1,1,1,?,?)
                    """,id,OWNER,id+".txt",TENANT,CLIENT);
            db.update("""
                    INSERT INTO agent_personal_workspace_file_version(file_id,owner_jiacn,version,original_filename,content_mime_type,
                        byte_length,content_hash,storage_uri,created_at,tenant_id,client_id)
                    VALUES (?,?,1,?,?,?,?,?,1,?,?)
                    """,id,OWNER,id+".txt",blob.mimeType(),blob.byteLength(),blob.sha256(),blob.storageUri(),TENANT,CLIENT);
            db.update("""
                    INSERT INTO agent_personal_workspace_task_file_link(relation_id,owner_jiacn,task_id,file_id,file_version,
                        link_role,link_state,relation_revision,created_at,tenant_id,client_id)
                    VALUES (?,?,?,?,1,'INPUT','ACTIVE',1,1,?,?)
                    ""","rel-"+id,OWNER,scope.taskId(),id,TENANT,CLIENT);
        }
        var legacy=new AgentLegacyTaskCompatibilityService(meta,members,work,identities,tx,actualEvents);
        ReflectionTestUtils.setField(legacy,"teams",store);
        var quoteRows=sql.getMapper(EconomyTaskBillingMapper.class);
        var billing=transactional(new TaskBillingServiceImpl(quoteRows,ledger,posting,new ObjectMapper(),
                mock(cn.jia.economy.pricing.TaskPricingService.class)),TaskBillingService.class);
        var bootstrapRows=new AgentTaskBountyBootstrapOutboxDaoImpl(sql.getMapper(AgentTaskBountyBootstrapOutboxMapper.class));
        if (skillPeer!=null) {
            snapshots=requirements;
            pointReads=new AgentTaskDeliberationOperationReadServiceImpl(grants,bootstrapRows,
                    new ControlledImageBridgeOperationDaoImpl(sql.getMapper(ControlledImageBridgeOperationMapper.class)),
                    requirements,tx,new ObjectMapper());
        }
        var catalogue=new AgentTaskExecutionGrantServiceImpl(grants,bootstrapRows,
                links,workspace,legacy,identities,tx,new ObjectMapper(),requirements,billing,meta,hosting,
                mock(cn.jia.agent.service.recommendation.ScopedBenchmarkEnrollment.class));
        catalogue.setAssigneeAuthority(guards);
        catalogue.setDeliberationRuntime(ready);
        assignments=catalogue;
        var materials=new TeamMaterials(catalogue,requirements,workspace,links);
        var funding=new PersistedFundedBountyLegacyGuard(sql.getMapper(AgentTaskFundingMapper.class),source);
        var plans=new TeamPlans(policy,store);
        access=new TeamAuthority(tx,store,plans,candidates,policy,materials,grants,work,members);
        var signing=new TeamSigning(store,policy,materials,candidates,grants,members,work,legacy,funding);
        operations=new TeamOperations(access,store,materials,candidates);
        mandates=new TeamMandates(store,policy,materials,candidates,access,operations,plans,signing);
        recovery=new TeamRecovery(store,access,mandates,policy);
        tasks=new TeamTasks(access,store,policy,materials,operations,new TeamPreviews(policy,candidates,materials,plans,signing),mandates,work);
        beans.registerSingleton("access",access); beans.registerSingleton("usage",usage);
        events=new cn.jia.agent.config.AgentTaskEventsGate(org.springframework.boot.context.properties.bind.Binder.get(env)
                .bind("agent.task-events",cn.jia.agent.config.AgentTaskEventsProperties.class).get());
        assertTrue(events.allows(TENANT,CLIENT));
        assertFalse(events.allows(TENANT,"other"));
        var owners=prepareRuntime(identities,rt,registry,installs);
        // Exercise the actual task projection: only an open root enables ASSIGN in the hall.
        var personas=mock(AgentPersonaDao.class);
        for(String x:agents())when(personas.findCatalogPersona(TENANT,CLIENT,"persona-"+x))
                .thenReturn(new AgentPersonaEntity().setPersonaCode("persona-"+x));
        var detailService=new AgentServiceImpl(rt,identities,personas,null,meta,members,legacy,null,null,
                beans.getBeanProvider(cn.jia.agent.event.AgentEventPublisher.class),beans.getBeanProvider(cn.jia.task.service.TaskService.class),null,null,new AgentScopePublicationCoordinator(),null,tx,actualEvents,
                new cn.jia.core.security.FixedTenantAdmissionPolicy(TENANT,CLIENT));
        detailService.setRequirementSnapshots(requirements);
        detailService.setExternalServicePolicies(external);
        detailService.setHostingWorkAdmission(hosting);
        details=spy(detailService);
        var rows=new DispatchStore(db);var changes=new DispatchWork(work,meta);
        var pump=transactional(new TeamDispatchPump(access,policy,store,rows,changes,60000L),TeamDispatchPump.class);
        var partition=new cn.jia.core.security.FixedTenantAdmissionPolicy(TENANT,CLIENT);
        if (resident) {
            queue=new ResidentQueue(services,db,sql,manager,partition,recovery,rows,pump);
            if (!indexed) queue.start(httpDirectory);
        } else {
            var cron=mock(CronScheduleService.class);
            doAnswer(i->{definition=i.getArgument(0);return null;}).when(cron).register(any());
            beans.registerSingleton("manualClock",(SchedulingReadiness)(client,handler)->CLIENT.equals(client) && "agent.team-dispatch".equals(handler));
            job=new TeamDispatchJob(cron,partition,recovery,rows,pump,env,beans.getBeanProvider(SchedulingReadiness.class));
            job.onApplicationEvent(null);beans.registerSingleton("job",job);
        }
        var dispatch=new TeamDispatch(access,policy,store,rows,changes,candidates,materials,beans.getBeanProvider(TeamDispatchJob.class));
        beans.registerSingleton("dispatch",dispatch);
        var executions=new PersonalWorkspaceExecutionDaoImpl(sql.getMapper(PersonalWorkspaceExecutionMapper.class),sql.getMapper(PersonalWorkspaceExecutionInputMapper.class),sql.getMapper(PersonalWorkspaceExecutionOutputMapper.class));
        nativeService=new TeamNativeService(db,access,store,work,members,meta,rt,auth,workspace,storage,executions,beans.getBeanProvider(TeamBilling.Usage.class),beans.getBeanProvider(TeamExchange.Projection.class),beans.getBeanProvider(NativeConversationWorkDiscovery.class),env);
        beans.registerSingleton("native",nativeService);
        var offers=transactional(new cn.jia.economy.team.TeamOfferPublicationService(db,gate),cn.jia.economy.task.TeamOfferPublication.class);
        beans.registerSingleton("offerPublication",offers);
        beans.registerSingleton("teamEarnings",transactional(new cn.jia.economy.team.TeamEarningsService(db,gate),
                cn.jia.economy.task.TeamEarnings.class));
        var supply=transactional(new TeamSupplyService(db,env,identities,hosting,beans.getBeanProvider(TeamSupplyService.Evidence.class),
                beans.getBeanProvider(cn.jia.economy.task.TeamOfferPublication.class),
                beans.getBeanProvider(cn.jia.economy.task.TeamEarnings.class)),TeamSupplyService.class);
        beans.registerSingleton("supply",supply);
        var close=new TeamClose(access,policy,store,db,work,meta,members,grants,new AgentTaskArtifactDaoImpl(sql.getMapper(AgentTaskArtifactMapper.class)),new AgentTaskFormalDeliveryDaoImpl(sql.getMapper(AgentTaskFormalDeliveryMapper.class)),executions,beans.getBeanProvider(TeamExchange.Gateway.class),beans.getBeanProvider(TeamReview.Thread.class));
        beans.registerSingleton("close",close);
        var swap=new cn.jia.agent.service.impl.team.replacement.TeamReplacement(access,policy,store,plans,candidates,materials,signing,operations,dispatch,work,members,grants,db);
        beans.registerSingleton("swap",swap);
        if(skillPeer==null) {
            cancellation=new AgentTaskCancellationServiceImpl(tx,new AgentTaskStateServiceImpl(meta,members,work,tx,actualEvents,mock(AgentWorkItemDependencyService.class)),work,grants,
                    new AgentTaskCancellationDaoImpl(sql.getMapper(AgentTaskCancellationMapper.class)),mock(TaskBillingService.class),mock(TaskBenchmarkAdmission.class),
                    mock(TaskExecutionCancellationService.class),mock(cn.jia.chat.service.TaskDiscussionCancellation.class),mock(AgentWorkItemLeaseService.class),mock(AgentTaskProviderCostConsentService.class),executions);
            cancellation.setTeamClose(close);
        }
        if (fresh) {
            var plansService=new cn.jia.task.service.impl.TaskServiceImpl();
            ReflectionTestUtils.setField(plansService,"baseDao",wire(new cn.jia.task.service.impl.TaskPlanDaoImpl(),sql.getMapper(cn.jia.task.mapper.TaskPlanMapper.class)));
            ReflectionTestUtils.setField(plansService,"taskItemDao",wire(new cn.jia.task.service.impl.TaskItemDaoImpl(),sql.getMapper(cn.jia.task.mapper.TaskItemMapper.class)));
            beans.registerSingleton("plans",transactional(plansService,cn.jia.task.service.TaskService.class));
            var taskLinks=new PersonalWorkspaceTaskLinkServiceImpl(links);
            creation=transactional(new AgentTaskCreationOperationServiceImpl(
                    new AgentTaskCreationOperationDaoImpl(sql.getMapper(AgentTaskCreationOperationMapper.class)),
                    details,requirements,taskLinks,links,workspace,
                    new ObjectMapper(),partition),AgentTaskCreationOperationService.class);
            if (skillPeer!=null) {
                var submit=transactional(new HallTaskCreationServiceImpl(creation,meta,
                        beans.getBeanProvider(cn.jia.task.service.TaskService.class),partition),HallTaskCreationService.class);
                drafts=transactional(new HallRequestDraftServiceImpl(new HallRequestDraftDaoImpl(sql.getMapper(HallRequestDraftMapper.class),partition),
                        mock(HallPrivateCaseDao.class),mock(PersonalWorkspaceExecutionService.class),workspace,meta,details,null,
                        new cn.jia.agent.config.PersonalWorkspaceExecutionProperties(null),submit,partition),HallRequestDraftService.class);
            }
            var claims=transactional(new PersonalWorkspaceOperationClaimTx(workspace),PersonalWorkspaceOperationClaimTx.class);
            var writes=transactional(new PersonalWorkspaceWriteService(workspace,claims),PersonalWorkspaceWriteService.class);
            filesService=new PersonalWorkspaceServiceImpl(workspace,storage,writes);
            if(skillPeer!=null) {
                var inbox=new PersonalWorkspaceExecutionServiceImpl(executions,workspace,links,rt,storage,writes,
                        new cn.jia.agent.config.PersonalWorkspaceExecutionProperties(null));
                inbox.setRuntimeAuthentication(auth);
                ReflectionTestUtils.setField(inbox,"conversationExecutionEnabled",true);
                ordinaryInbox=inbox;
            }
            var managementRows=sql.getMapper(SkillManagementMapper.class);
            var specs=new PublishedCapabilityQuoteSpecs(sql.getMapper(CapabilityQuoteSpecMapper.class));
            var trade=new SkillTradeServiceImpl(sql.getMapper(SkillTradeMapper.class),ledger,posting,gate);
            beans.registerSingleton("agentService",details);
            skillVersions=new SkillAgentVersions(sql.getMapper(SkillInstallationMapper.class),rt,
                    beans.getBeanProvider(AgentService.class),owners,manager);
            management=skillPeer==null?null:new ManagedOrderSkill(httpDirectory,sql,
                    new cn.jia.agent.position.PositionSkillStore(db),manager,partition,rt,installs,identities,
                    hosting,trade,specs,skillVersions,auth,skillSessions,managedReceipt,beans.getBeanProvider(AgentService.class));
            if(management!=null) {
                managed=management.connect("channel-b",managedReceipt);
                secondProvider=management.connect("channel-a",secondReceipt);
            }
            var skills=management!=null?management.skills:InstalledPurposeHttpFixture.reader(managementRows,manager,partition,auth,skillSessions,
                    sql.getMapper(SkillCatalogMapper.class),sql.getMapper(SkillInstallationMapper.class),trade,specs);
            skills.setRelationshipAuthorizations(new SkillRelationshipAuthorizations(managementRows,true));
            pricing=new OrdinaryScopePricing(db,sql,TENANT,CLIENT,specs,skills);
            ReflectionTestUtils.setField(catalogue,"pricingProfiles",pricing.profiles);
            if (managed!=null) {
                bootstrap=new AgentTaskBountyBootstrapOutboxServiceImpl(bootstrapRows,new ObjectMapper(),manager,requirements,partition);
                var installed=new cn.jia.agent.skill.InstalledSkillDescriptorService(identities,sql.getMapper(SkillCatalogMapper.class),
                        sql.getMapper(SkillInstallationMapper.class),trade);
                installed.setManagement(skills,managementRows);
                var skillPolicy=new TaskSkillPolicyServiceImpl(meta,grants,identities,requirements,auth);
                skillPolicy.setAssigneeAuthority(guards);
                var caps=new ChatActionCapabilityService(installed,skillSessions,skillPolicy);
                caps.setNativeSessions(ready);caps.setNativeExecutions(ordinaryInbox);
                discussionEntry=wireDiscussion(sql,tx,meta,guards,executions,caps,new TaskLinkedMaterialReaderImpl(links,storage),partition,
                        members,work,actualEvents,billing,grants,close);
            }
            var inputs=new RecommendationMaterials(taskLinks,filesService);
            if(indexed) {
                var observation=new org.springframework.transaction.support.TransactionTemplate(manager);
                if (managed==null) pricing.install(observation,provider(SKILLED),SKILLED);
                search=new RecommendationHttpTestWiring(details,skills,inputs,tx,text->{
                    if(text.lines().anyMatch(inlineQueryTitles::contains)) {
                        assertFalse(text.contains("原始文件名:"));
                    } else {
                        assertTrue(text.contains("事项: 读书会通知核对"));
                        for(var src:sources())assertTrue(text.contains("原始文件名: "+src.filename()));
                    }
                    assertFalse(text.contains("私有标记"));
                });
                publicSkills=skills;
                if (resident) {
                    env.setProperty("jia.agent.capability-index.enabled","true");
                    // Keep the periodic recovery case, but never let a fast sweep mask missing install events.
                    int later=java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(30).getMinute();
                    env.setProperty("jia.agent.capability-index.repair-cron",managed==null?"*/2 * * * * *":"0 "+later+" * * * *");
                    queue.registerJobs=ctx->{
                        var startIndex=search.registerSkillRepair(ctx,skillSessions,skills,managed!=null);
                        if (managed==null) return startIndex;
                        // Test context only. Delay ApplicationReady until committed work is waiting for recovery.
                        env.setProperty("chat.bounty-bootstrap.enabled","true");
                        var jobs=ctx.getBeanFactory();
                        jobs.registerSingleton("signedOrders",bootstrap);
                        jobs.registerSingleton("discussionEntry",discussionEntry);
                        jobs.registerSingleton("discussionContext",discussionContext);
                        ctx.register(ChatBountyBootstrapRelay.class);
                        jobs.registerSingleton("dispatchAuthority",discussionAuthority);
                        jobs.registerSingleton("dispatchOrigins",dispatchOrigins);
                        ctx.registerBean(ChatDeliberationOutboxRelay.class,()->sender);
                        var wakeups=new AgentTaskBountyBootstrapWakeupPublisher(ctx);
                        catalogue.setBootstrapWakeups(wakeups);bootstrap.setBootstrapWakeups(wakeups);
                        return ()->{
                            startIndex.run();
                            discussionRelay=ctx.getBean(ChatBountyBootstrapRelay.class);
                            assertTrue(discussionRelay.isRunning());
                        };
                    };
                    queue.start(httpDirectory);
                } else {
                    search.repairSkill(TENANT,CLIENT,SKILLED,skills,true);
                    search.refresh();
                }
            } else single=RecommendationHttpTestWiring.offline(tx,details,skills,inputs);
            var batches=transactional(new TaskQuoteBatchStore(quoteRows,new ObjectMapper()),TaskQuoteBatches.class);
            beans.registerSingleton("catalogue",catalogue);
            ReflectionTestUtils.invokeMethod(requirements,"scopeDependencies",beans.getBeanProvider(AgentTaskExecutionGrantService.class),meta);
            ReflectionTestUtils.invokeMethod(requirements,"confirmationActor",new AuthenticatedRequirementConfirmationActor(partition));
            ReflectionTestUtils.invokeMethod(requirements,"capabilitySpecifications",pricing.specs);
            var edit=new AgentTaskRequirementEditServiceImpl(tx,requirements,taskLinks,meta,
                    beans.getBeanProvider(cn.jia.task.service.TaskService.class),db);
            edit.scopeOptions(pricing.specs);
            edits=new cn.jia.agent.api.AgentTaskRequirementEditController(edit);
            var baseline=transactional(new cn.jia.economy.service.impl.GroupBudgetQuotesService(
                    sql.getMapper(cn.jia.economy.mapper.GroupBaselineMapper.class)),cn.jia.economy.task.GroupBudgetQuotes.class);
            quotes=QuoteHttpTestWiring.scoped(tx,batches,requirements,catalogue,external,inputs,billing,
                    pricing.profiles,pricing.specs,pricing.routes,pricing.policies,baseline,hosting);
            createOrdinaryTask(env);
        }
        assertEquals(3,policy.newOrder(scope).maxMembers());
        assertTrue(close.ready(scope) && nativeService.ready(scope) && chat.ready(scope));
    }
    private void addOfflineIdentity(String id,String owner,long bindingId,String label) {
        db.update("""
                INSERT INTO agent_persona_binding(id,jiacn,persona_code,agent_id,bound_at,status,tenant_id,client_id,create_time,update_time)
                VALUES (?,?,?,?,1,1,?,?,1,1)
                """,bindingId,owner,"persona-"+label,id,TENANT,CLIENT);
        db.update("""
                INSERT INTO agent_identity_registry(canonical_agent_id,canonical_type,lifecycle_status,client_id,owner_jiacn,tenant_id,
                 binding_id,provisioned_at,activated_at,audit_reason,create_time,update_time)
                VALUES (?,'OPAQUE','ACTIVE',?,?,?,?,1,1,'isolated-canary',1,1)
                """,id,CLIENT,owner,TENANT,bindingId);
        db.update("INSERT INTO agent_runtime(id,agent_id,name,owner_jiacn,binding_id,status,tenant_id,client_id) VALUES (?,?,?,?,?,'offline',?,?)",
                bindingId,id,"Agent-"+label,owner,bindingId,TENANT,CLIENT);
    }
    private static long binding(String id) { return id.equals("agt_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")?1:id.equals("agt_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")?2:id.equals("agt_dddddddddddddddddddddddddddddddd")?4:3; }
    private Map<String,Object> preview() {
        if(notice) return Map.of("taskVersion",initialVersion(),"requirementRevision","1","template","notice:1","goals",List.of("basis","notice"),"mode","MANUAL",
                "preferences",List.of(Map.of("slot","base","agentId","agt_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),Map.of("slot","change","agentId","agt_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")),
                "sources",sources().stream().map(Material::selection).toList(),
                "replacementPolicy",Map.of("enabled",false,"alternates",List.of(),"lockedSlots",List.of("base"),"maxChanges",0,"expiresAtMs","0"));
        return Map.of("taskVersion",initialVersion(),"requirementRevision","1","goals",List.of("shots","social"),"mode","MANUAL",
                "preferences",List.of(Map.of("slot","copy","agentId","agt_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"),Map.of("slot","story","agentId","agt_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")),
                "sources",sources().stream().map(Material::selection).toList(),
                "replacementPolicy",Map.of("enabled",false,"alternates",List.of(),"lockedSlots",List.of("copy"),"maxChanges",0,"expiresAtMs","0"));
    }

    private PersonalWorkspaceService filesService;
    private Material upload(Material src) throws Exception {
        String boundary="form-"+UUID.randomUUID();
        String body="--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+src.filename()+
                "\"\r\nContent-Type: text/plain\r\n\r\n"+src.text()+"\r\n--"+boundary+"--\r\n";
        String rid=UUID.randomUUID().toString();
        var req=HttpRequest.newBuilder(URI.create(origin+"/agent/personal-workspace/files"))
                .timeout(java.time.Duration.ofSeconds(35)).header("X-Request-Id",rid)
                .header("Authorization","Bearer "+httpToken(OWNER,PAYER))
                .header("Idempotency-Key",UUID.randomUUID().toString())
                .header("Content-Type","multipart/form-data; boundary="+boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try(var client=HttpClient.newHttpClient()) {
            var response=client.send(req,HttpResponse.BodyHandlers.ofString());
            var tree=new ObjectMapper().readTree(response.body());
            assertEquals(201,response.statusCode(),tree.path("code").asText());
            assertEquals("E0",tree.path("code").asText());
            assertEquals(rid,tree.path("requestId").asText());
            assertEquals("COMMITTED",tree.at("/data/operation/state").asText());
            assertEquals("1",tree.at("/data/version/version").asText());
            assertEquals(sha(src.text()),tree.at("/data/version/sha256").asText());
            String id=tree.at("/data/file/fileId").asText();
            assertFalse(id.isBlank());
            assertEquals(id,tree.at("/data/version/fileId").asText());
            return new Material(src.slot(),src.text(),id);
        }
    }
    private AgentTaskCreationOperationService creation;
    private HallRequestDraftService drafts;
    private static final String SECOND_AGENT="agt_"+"a".repeat(32);
    private static final String SKILLED="agt_"+"b".repeat(32);
    private boolean indexed;
    private final cn.jia.chat.handler.SkillExecutionSessionRegistry skillSessions=new cn.jia.chat.handler.SkillExecutionSessionRegistry();
    private cn.jia.agent.skill.SkillManagementService publicSkills;
    private RecommendationHttpTestWiring search;
    private RecommendationHttpTestWiring.ReadOnlyRecommendation single;
    private IndependentTaskQuoteController quotes;
    private cn.jia.agent.api.AgentTaskRequirementEditController edits;
    private OrdinaryScopePricing pricing;
    private static void ordinaryAdmission(org.springframework.core.env.ConfigurableEnvironment env,String taskId) {
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("ordinary",
                Map.of("cyf.grey.ordinary-tasks.enabled","true","cyf.grey.ordinary-tasks.quotes-enabled","true",
                        "cyf.team.grey-task-ids",taskId)));
    }
    private void assertInstallationSettled() {
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_skill_order",Integer.class));
        assertSkillPayment(SKILLED,"skill-wallet");
    }
    private void assertSkillPayment(String agent,String wallet) {
        assertEquals(50,balance(wallet));
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM economy_skill_order o JOIN economy_escrow e
                ON e.tenant_id=o.tenant_id AND e.client_id=o.client_id AND e.business_id=o.order_id AND e.escrow_id=o.escrow_id
                WHERE o.tenant_id=? AND o.client_id=? AND o.target_agent_id=? AND o.buyer_id=? AND o.price_wen=50
                  AND e.business_type='SKILL_ORDER' AND e.payer_account_id=? AND e.gross_wen=50
                  AND e.captured_wen=50 AND e.refunded_wen=0
                """,Integer.class,TENANT,CLIENT,agent,"user-"+provider(agent),wallet));
    }
    private void assertUnsigned() {
        assertEquals(2000,balance("test-wallet"));
        assertEquals(installationEscrows,db.queryForList("SELECT * FROM economy_escrow"));
        for (String table:List.of("agent_task_execution_grant","agent_team_run","economy_team_allocation"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
    }
    private String createDirectTask(Map<String,Object> command,List<Map<String,String>> attachments) throws Exception {
        String key="ordinary-create-001";
        var receipt=request(CREATE,key,command,OWNER,PAYER,201);
        String id=(String)receipt.get("taskId");
        assertEquals("COMMITTED",receipt.get("state"));
        assertEquals("1",receipt.get("requirementRevision"));
        assertEquals("0",((Map<?,?>)receipt.get("task")).get("taskVersion"));
        assertEquals(attachments.stream().sorted(Comparator.comparing(ref->ref.get("fileId"))).toList(),receipt.get("attachments"));
        var lookup=request(CREATE+"/request",key,null,OWNER,PAYER,200);
        assertEquals(receipt.get("operationId"),lookup.get("operationId"));
        assertEquals(id,request(CREATE,key,command,OWNER,PAYER,200).get("taskId"));
        return id;
    }
    private void createOrdinaryTask(org.springframework.core.env.ConfigurableEnvironment env) throws Exception {
        var spec=Path.of(System.getenv("CYF_TEAM_SPEC_DIR"));
        for (String name:List.of("grey-creation-preflight.sql","grey-preflight.sql"))
            assertEquals(List.of(),db.queryForList(Files.readString(spec.resolve(name))),name);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_task_meta",Integer.class));
        startServer();
        var originals=sources();
        var inputs=new ArrayList<Material>();
        for (var src:originals) inputs.add(upload(src));
        uploaded=List.copyOf(inputs);
        assertNotEquals(uploaded.getFirst().fileId(),uploaded.getLast().fileId());
        var attachments=sources().stream().map(src->Map.of("fileId",src.fileId(),"version","1")).toList();
        String title=notice?"读书会通知核对":"写社群预告和分镜";
        var command=Map.<String,Object>of("title",title,"attachments",attachments);
        String id=drafts==null?createDirectTask(command,attachments):submitHallTask("pair",title,attachments);
        assertTrue(id.matches("[1-9][0-9]{0,18}"));
        scope=new TeamScope(TENANT,CLIENT,OWNER,id);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_task_creation_operation",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM task_item WHERE plan_id=?",Integer.class,id));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_personal_workspace_task_file_link WHERE task_id=? AND link_role='INPUT' AND link_state='ACTIVE'",Integer.class,id));
        String path="@"+taskPath();
        var before=(List<?>)request(path+"/assignee-candidates?pageSize=50","",null,OWNER,PAYER,200).get("items");
        long owned=agents().stream().filter(x->OWNER.equals(provider("agt_"+x.repeat(32)))).count();
        assertEquals(owned,before.size());
        request(path+"/assignee-candidates?pageSize=50","",null,"other","user-other",404);
        assertOrdinaryRecommendation(before);
        for(String x:agents()) {
            String agent="agt_"+x.repeat(32);
            if(!OWNER.equals(provider(agent)))request(path+"/quotes","pre-opt-in-"+x,
                    Map.of("expectedTaskVersion","0","agentIds",List.of(agent)),OWNER,PAYER,404);
        }
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_quote_batch",Integer.class));
        request(path+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,409);
        request("/options","",null,OWNER,PAYER,403);
        request("/previews",PREVIEW,preview(),OWNER,PAYER,403);
        if (reversePair || cancellationControl) {
            String second;
            if (drafts!=null) second=submitHallTask("refund",title,attachments);
            else {
                var next=request(CREATE,"ordinary-create-002",command,OWNER,PAYER,201);
                second=(String)next.get("taskId");
                assertEquals("COMMITTED",next.get("state"));
            }
            assertTrue(second.matches("[1-9][0-9]{0,18}")); assertNotEquals(id,second);
            otherOrder=new TeamScope(TENANT,CLIENT,OWNER,second);
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_personal_workspace_task_file_link WHERE task_id=? AND link_role='INPUT' AND link_state='ACTIVE'",Integer.class,second));
            request("@/agent/tasks/"+second+"/team/previews",PREVIEW,preview(),OWNER,PAYER,403);
        }
        assertUnsigned();
        stopServer();
        // Re-register the production filters with precisely the server-issued IDs, keeping SQL and storage.
        ordinaryAdmission(env,otherOrder==null?id:id+","+otherOrder.taskId());
        clearInvocations(details);
    }
    private void startHttp() throws Exception { startHttp(true); }
    private void startHttp(boolean declareTeam) throws Exception {
        startServer();
        for (String x:agents()) {
            String id="agt_"+x.repeat(32);
            if(!OWNER.equals(provider(id))) policy(id,true,0);
            else assertEquals(false,request("@/agent/"+id+"/external-service-policy","",null,OWNER,PAYER,200).get("enabled"));
        }
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_team_capability",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer",Integer.class));
        if (declareTeam) publishTeam();
    }
    private void startServer() throws Exception {
        signingKey = new byte[32]; new SecureRandom().nextBytes(signingKey);
        var decoder = NimbusJwtDecoder.withSecretKey(new SecretKeySpec(signingKey, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer("cyf-agent-billing-fixture"));
        httpServer = new Tomcat(); httpServer.setBaseDir(httpDirectory.toString()); httpServer.setPort(0);
        httpServer.getConnector().setProperty("address", "127.0.0.1");
        var context = httpServer.addContext("", Files.createTempDirectory(httpDirectory,"webroot").toString());
        context.setParentClassLoader(getClass().getClassLoader());
        httpContext = new AnnotationConfigWebApplicationContext(); httpContext.setServletContext(context.getServletContext());
        httpContext.setParent(services);
        httpContext.setEnvironment(services.getEnvironment());
        httpContext.register(HttpApp.class,AgentTaskDeliveryReviewController.class,cn.jia.oauth.config.EsSecurityContextConfig.class,
                cn.jia.agent.api.TeamSupplyController.class);
        // A finite broker models a reconnect with no new wakeups. The head comes from the signed SQL run.
        when(broker.stream(any())).thenReturn(reactor.core.publisher.Flux.empty());
        httpContext.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("jwtDecoder", decoder);
            var admission=new cn.jia.core.security.FixedTenantAdmissionPolicy(TENANT,CLIENT);
            factory.registerSingleton("admission",admission);
            if (fresh) {
                factory.registerSingleton("files",new cn.jia.agent.api.PersonalWorkspaceController(filesService));
                factory.registerSingleton("creation",new cn.jia.agent.api.AgentTaskCreationOperationController(creation));
                if(drafts!=null) {
                    factory.registerSingleton("drafts",new cn.jia.agent.api.HallRequestDraftController(drafts));
                    factory.registerSingleton("submissions",new cn.jia.agent.api.HallSubmissionController(drafts));
                }
                factory.registerSingleton("recommendations",indexed?search.controller:single.controller());
                factory.registerSingleton("quotes",quotes);
                factory.registerSingleton("edits",edits);
            }
            factory.registerSingleton("picker",new cn.jia.agent.api.AgentExternalServicePolicyController(external,new ObjectMapper(),admission));
            factory.registerSingleton("events",new cn.jia.agent.api.AgentTaskEventStreamController(mock(AgentTaskEventAccessService.class),
                    mock(AgentTaskEventReplayService.class),events,new TeamEventService(access,broker,admission)));
            factory.registerSingleton("legacyReviews",skillPeer==null?mock(ChatTaskDeliveryReviewService.class):reviewDecisions);
            factory.registerSingleton("legacyReads",skillPeer==null?mock(ChatTaskDeliveryReviewReadService.class):reviewReads);
            factory.registerSingleton("sender",new HumanSenderIdentityResolver(mock(cn.jia.user.service.UserService.class)));
            factory.registerSingleton("tenants",new TenantScopeResolver());
            factory.registerSingleton("detail",new cn.jia.agent.api.AgentController(details,mock(AbilityEvaluationService.class)));
            factory.registerSingleton("cancel",new AgentTaskCancellationController(cancellation));
            factory.registerSingleton("revise",new cn.jia.chat.api.TeamRevisionController(chat,new cn.jia.core.security.FixedTenantAdmissionPolicy(TENANT,CLIENT)));
            var rc=new cn.jia.agent.api.PersonalWorkspaceConversationRuntimeController(
                    skillPeer==null?mock(PersonalWorkspaceExecutionService.class):ordinaryInbox,auth);
            rc.setTeamNative(nativeService);factory.registerSingleton("runtime",rc);factory.registerSingleton("auth",auth);

            factory.registerSingleton("team", new cn.jia.agent.api.TeamTaskController(tasks,operations,new cn.jia.core.security.FixedTenantAdmissionPolicy(TENANT,CLIENT)));
        });
        httpContext.refresh();
        assertNotNull(httpContext.getBean(AgentTaskDeliveryReviewController.class));
        installDispatcher(context,httpContext);
        httpServer.start(); origin = "http://127.0.0.1:" + httpServer.getConnector().getLocalPort();
    }
    private String supplyPath(String x) { return "@/agent/agt_"+x.repeat(32)+"/team-supply/approved-"+x; }
    private Map<String,Object> supply(String x,boolean accepted,int expected,int status) throws Exception {
        return supply(x,accepted,expected,status,"",slot(x));
    }
    private Map<String,Object> supply(String x,boolean accepted,int expected,int status,String suffix,String role) throws Exception {
        return supply(x,accepted,expected,status,suffix,role,"supply-request-"+x+"-"+expected+suffix);
    }
    private Map<String,Object> supply(String x,boolean accepted,int expected,int status,String suffix,String role,String key) throws Exception {
        String id="agt_"+x.repeat(32), owner=provider(id), subject="user-"+owner, path=supplyPath(x)+suffix;
        var terms=request(path,"",null,owner,subject,200);
        assertEquals(id,terms.get("agentId")); assertEquals(role,terms.get("slot"));
        assertEquals(String.valueOf(expected),terms.get("revision"));
        assertEquals(template(),terms.get("template"));
        assertEquals(Map.of("a","57","b","96","c","38","d","57").get(x),terms.get("netWen"));
        assertFalse(terms.containsKey("ownerJiacn") || terms.containsKey("bindingId"));
        var write=Map.<String,Object>of("approvalDigest",terms.get("approvalDigest"),"expectedRevision",String.valueOf(expected),"accepted",accepted);
        var response=request(path,key,write,owner,subject,status);
        if (status!=200) return write;
        assertEquals(accepted,response.get("accepted")); assertEquals(String.valueOf(expected+1),response.get("revision"));
        assertEquals(response,request(path+"/request",key,null,owner,subject,200));
        return write;
    }
    private void publishTeam() throws Exception {
        poll(true);
        for (String x:agents()) supply(x,true,0,200);
        assertEquals(agents().size(),db.queryForObject("SELECT COUNT(*) FROM agent_team_capability",Integer.class));
        assertEquals(agents().size(),db.queryForObject("SELECT COUNT(*) FROM economy_team_offer WHERE accepted=1",Integer.class));
    }
    private void installDispatcher(org.apache.catalina.Context context, AnnotationConfigWebApplicationContext httpContext) {
        var wrapper=Tomcat.addServlet(context, "dispatcher", new DispatcherServlet(httpContext)); wrapper.setLoadOnStartup(1); wrapper.setAsyncSupported(true);
        wrapper.setMultipartConfigElement(new jakarta.servlet.MultipartConfigElement(httpDirectory.toString(),1000000,2000000,1000000));
        context.addServletMappingDecoded("/", "dispatcher");
        if (exercisePause) addHttpFilter(context,"holdFinalUpload",(request,response,chain)->{
            var http=(jakarta.servlet.http.HttpServletRequest)request;
            // Hold the HTTP upload before Spring starts a transaction, not the admission or model.
            if (finalUpload && http.getRequestURI().contains("/outputs/")) {
                uploadArrived.countDown();
                try {
                    if (!continueUpload.await(20,TimeUnit.SECONDS)) throw new jakarta.servlet.ServletException("pause timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt(); throw new jakarta.servlet.ServletException(interrupted);
                }
            }
            chain.doFilter(request,response);
        });
        addHttpFilter(context, "requestId", new RequestIdFilter());
        addHttpFilter(context, "contextLifecycle", new cn.jia.core.filter.EsContextFilter());


        addHttpFilter(context, "security", new DelegatingFilterProxy("springSecurityFilterChain", httpContext));
        for (String name:List.of("esSecurityContextFilter","minimalGreyTenantRouteFilter")) {
            var registration=httpContext.getBean(name,org.springframework.boot.web.servlet.FilterRegistrationBean.class);
            addHttpFilter(context,name,registration.getFilter());
        }
    }
    private static void addHttpFilter(org.apache.catalina.Context context, String name, jakarta.servlet.Filter filter) {
        var def = new FilterDef(); def.setFilterName(name); def.setFilter(filter); def.setAsyncSupported("true"); context.addFilterDef(def);
        var map = new FilterMap(); map.setFilterName(name); map.addURLPattern("/*");
        map.setDispatcher(DispatcherType.REQUEST.name()); context.addFilterMap(map);
    }
    private String httpToken(String actor,String user) throws Exception {
        var encoder = Base64.getUrlEncoder().withoutPadding(); long now = Instant.now().getEpochSecond();
        String header = encoder.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = encoder.encodeToString(new ObjectMapper().writeValueAsBytes(Map.of(
                "iss", "cyf-agent-billing-fixture", "sub", user, "jiacn", actor, "tenant_id", TENANT,
                "client_id", CLIENT, "iat", now, "exp", now + 3600)));
        String content = header + "." + payload; var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
        return content + "." + encoder.encodeToString(mac.doFinal(content.getBytes(StandardCharsets.US_ASCII)));
    }
    private Map<String,Object> request(String path,String key,Map<String,Object> data,String actor,String user,int status) throws Exception {
        return exchange(path,key,data,actor,user,Set.of(status)).body();
    }
    private record Reply(int status, Map<String,Object> body, tools.jackson.databind.JsonNode envelope) {}
    private Reply exchange(String path,String key,Map<String,Object> data,String actor,String user,Set<Integer> allowed) throws Exception {
        return exchange(path,key,data,actor,user,allowed,List.of());
    }
    private Reply exchange(String path,String key,Map<String,Object> data,String actor,String user,Set<Integer> allowed,
                           List<String> supplyViews) throws Exception {
        String rid=UUID.randomUUID().toString();
        var b=HttpRequest.newBuilder(URI.create(origin+(path.startsWith("@")?path.substring(1):taskPath()+"/team"+path)))
            .timeout(java.time.Duration.ofSeconds(35))
            .header("X-Request-Id",rid).header("Authorization","Bearer "+httpToken(actor,user));
        for (String view:supplyViews) b.header("Team-Supply-View",view);
        boolean put=path.contains("/external-service-policy") || path.contains("/team-supply") || path.contains("/requirements/edit");
        // Hall detail is an ordinary read for every task, not just the team canary.
        if (!put && !path.matches("@/agent/tasks/[^/?]+") && !path.contains("/assignee-candidates")
                && !path.startsWith(CREATE) && !path.startsWith("@/agent/hall/") && !path.endsWith("/recommend") && !path.endsWith("/quotes")) b.header("Team-Protocol","team-2");
        if(!key.isBlank())b.header("Idempotency-Key",key);
        if (path.equals("/operations/request")) b.header("Team-Operation","PREVIEW");
        if(data!=null)b.header("Content-Type","application/json").method(put?"PUT":"POST",HttpRequest.BodyPublishers.ofString(new ObjectMapper().writeValueAsString(Map.of("protocolVersion",1,"requestId",rid,"data",data))));
        try(var client=HttpClient.newHttpClient()) {
            var response=client.send(b.build(),HttpResponse.BodyHandlers.ofString());
            var tree=new ObjectMapper().readTree(response.body());
            if (!supplyViews.isEmpty()) assertEquals("private, no-store",response.headers().firstValue("Cache-Control").orElseThrow());
            assertTrue(allowed.contains(response.statusCode()),()->path+" status="+response.statusCode()+" code="+tree.path("code").asText());
            if(response.statusCode()!=200 && response.statusCode()!=201 && response.statusCode()!=202)return new Reply(response.statusCode(),Map.of(),tree);
            assertEquals("E0",tree.path("code").asText());assertEquals(rid,tree.path("requestId").asText());
            if(path.startsWith("@"))return new Reply(response.statusCode(),new ObjectMapper().readValue(tree.path("data").toString(),Map.class),tree);
            assertEquals("team-2",tree.path("data").path("schema").asText());
            return new Reply(200,TeamJson.object(tree.path("data").toString()),tree);
        }
    }
    private void assertReconnect(String lead,Object version) throws Exception {
        var uri=URI.create(origin+taskPath()+"/events?actorAgentId="+lead+"&sinceVersion=0");
        var req=HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(12))
                .header("Accept","text/event-stream").header("X-Request-Id",UUID.randomUUID().toString())
                .header("Authorization","Bearer "+httpToken(OWNER,PAYER)).build();
        try (var client=HttpClient.newHttpClient()) {
            var response=client.send(req,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,response.statusCode());
            var body=response.body();
            assertTrue(body.contains("event:task.event") && body.contains("id:task:"+scope.taskId()+":"+version));
            assertTrue(body.contains("\"redacted\":true"));
            assertFalse(body.contains(lead) || body.contains(OWNER) || body.contains(PAYER));
        }
    }
    private Map<String,Object> recommendedPreview() {
        var recommended=new HashMap<>(preview());
        recommended.put("mode","RECOMMENDED");
        recommended.put("preferences",List.of());
        recommended.put("replacementPolicy",Map.of("enabled",false,"alternates",List.of(),"lockedSlots",List.of(),"maxChanges",0,"expiresAtMs","0"));
        return recommended;
    }
    private Map<String,Object> manualConfirmation(String key) throws Exception {
        return confirmation(key,preview());
    }
    private Map<String,Object> confirmation(String key, Map<String,Object> input) throws Exception {
        return confirmationFields(request("/previews",key,input,OWNER,PAYER,200));
    }
    private Map<String,Object> confirmationFields(Map<String,Object> p) {
        assertEquals(true,p.get("available"));assertEquals("160",p.get("totalWen"));
        var body=new HashMap<>(p);
        body.keySet().retainAll(Set.of("taskVersion","requirementRevision","planId","planDigest","quoteId","assignments"));
        return body;
    }
    private void rejectStale(Map<String,Object> old,String key) throws Exception {
        request("/confirmations",key,old,OWNER,PAYER,409);
        assertEquals(2000,balance("test-wallet"));
        assertEquals(initialVersion(),db.queryForObject("SELECT task_version FROM agent_task_meta WHERE task_id=?",String.class,scope.taskId()));
        for(String table:List.of("agent_task_member","agent_task_work_item","agent_task_execution_grant","agent_team_run",
                "agent_team_attempt","economy_team_allocation","economy_team_usage"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
    }
    private void detach(String agent) {
        // Apply the same binding, registry and runtime transition as handover, without a real hosting lease.
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(tx->{
            String owner=provider(agent);
            var row=rt.findInScope(TENANT,CLIENT,agent);
            assertEquals(1,db.update("UPDATE agent_persona_binding SET status=0 WHERE id=? AND agent_id=? AND jiacn=? AND tenant_id=? AND client_id=? AND status=1",
                    binding(agent),agent,owner,TENANT,CLIENT));
            identities.suspendForBinding(TENANT,CLIENT,owner,binding(agent));
            assertEquals(1,rt.clearBindingAfterUnbind(row.getId(),agent,binding(agent),CLIENT,owner,System.currentTimeMillis()));
        });
        assertThrows(IllegalArgumentException.class,()->auth.currentRegisteredProof(TENANT,CLIENT,agent));
        assertFalse(ready.ready(new TaskDeliberationRuntimeLookup.Scope(TENANT,CLIENT,provider(agent),agent)));
    }
    private void assertIndexedRecommendation(boolean hybrid,String taskVersion) throws Exception {
        String path="@"+taskPath()+"/recommend";
        var version=Map.<String,Object>of("expectedTaskVersion",taskVersion);
        assertRanked(request(path,"",version,OWNER,PAYER,200),hybrid);
        request(path,"",version,"other","user-other",404);
        assertEquals(hybrid?1:0,search.encodes.get());
        assertUnsigned();
    }
    private void assertRanked(Map<String,Object> result,boolean hybrid) {
        assertEquals(hybrid?"READY":"DEGRADED",result.get("state"));
        assertEquals(hybrid?"HYBRID":"LEXICAL_ONLY",result.get("retrievalMode"));
        assertEquals(hybrid?List.of():List.of("CAPABILITY_VECTOR_INCOMPLETE"),result.get("degradedReasons"));
        assertEquals(true,result.get("candidateSetComplete"));
        var rows=(List<Map<String,Object>>)result.get("recommendations");
        assertEquals(2,rows.size());
        var first=rows.getFirst();
        assertEquals(SKILLED,((Map<?,?>)first.get("agent")).get("agentId"));
        var evidence=(List<Map<String,Object>>)first.get("evidence");
        assertEquals(1,evidence.size());
        assertEquals("INSTALLED_SKILL",evidence.getFirst().get("kind"));
        assertEquals("通知核对",evidence.getFirst().get("label"));
        assertEquals("agt_"+"a".repeat(32),((Map<?,?>)rows.getLast().get("agent")).get("agentId"));
        assertEquals(List.of(),rows.getLast().get("evidence"));
    }
    private void assertOrdinaryRecommendation(List<?> candidates) throws Exception {
        assertOrdinaryRecommendation(candidates,"0");
    }
    private void assertOrdinaryRecommendation(List<?> candidates,String taskVersion) throws Exception {
        String path="@"+taskPath()+"/recommend";
        var version=Map.<String,Object>of("expectedTaskVersion",taskVersion);
        int encodes=indexed?search.encodes.get():0;
        var response=request(path,"",version,OWNER,PAYER,200);
        assertEquals(candidates.isEmpty()?"NO_CANDIDATES":"NO_MATCH",response.get("state"));
        assertEquals("NOT_NEEDED",response.get("retrievalMode"));
        assertEquals(true,response.get("candidateSetComplete"));
        var rows=(List<?>)response.get("recommendations");
        assertEquals(candidates.size(),rows.size());
        var expected=new HashSet<>();
        for(var entry:candidates)expected.add(((Map<?,?>)entry).get("agentId"));
        for(var entry:rows){
            var row=(Map<?,?>)entry;
            assertEquals(List.of(),row.get("evidence"));
            assertTrue(expected.remove(((Map<?,?>)row.get("agent")).get("agentId")));
        }
        assertTrue(expected.isEmpty());
        request(path,"",version,"other","user-other",404);
        if(!indexed)single.verifyReads().run();
        else assertEquals(encodes,search.encodes.get()); // Empty evidence never requests a query vector.
    }
    private Map<String,Object> assertIndependentQuotes(List<Map<String,Object>> candidates) throws Exception {
        String path="@"+taskPath()+"/quotes",key="new-order-quote-01";
        var ids=candidates.stream().map(row->(String)row.get("agentId")).sorted().toList();
        var intent=Map.<String,Object>of("expectedTaskVersion","0","agentIds",ids);
        request(path,"",intent,OWNER,PAYER,400);
        request(path,key,Map.of("expectedTaskVersion","1","agentIds",ids),OWNER,PAYER,409);
        request(path,key,Map.of("expectedTaskVersion","0","agentIds",List.of(ids.getFirst(),"agt_"+"f".repeat(32))),OWNER,PAYER,404);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_quote",Integer.class));
        int beforePrice=ownershipReads.get();
        var result=request(path,key,intent,OWNER,PAYER,200);
        assertEquals(2,ownershipReads.get()-beforePrice,"quote target read and locked recheck");
        System.out.println("PRICE_AUTHORITY initial=1 recheck=1");
        assertEquals(scope.taskId(),result.get("taskId"));
        assertEquals("0",result.get("taskVersion"));
        var rows=(List<?>)result.get("quotes");
        assertEquals(ids.size(),rows.size());
        var receipts=new HashSet<>();
        for(int i=0;i<ids.size();i++) {
            var row=(Map<?,?>)rows.get(i);
            assertEquals(ids.get(i),row.get("agentId"));
            assertEquals("AVAILABLE",row.get("state"));
            var summary=(Map<?,?>)row.get("estimateSummary");
            assertEquals("FIXED_FALLBACK",summary.get("method"));
            assertEquals("FIXED_PRICE",summary.get("qualityStatus"));
            assertEquals("1",((Map<?,?>)row.get("amount")).get("amountMinor"));
            assertTrue(receipts.add(row.get("quoteId")));
            assertEquals(1,db.queryForObject("""
                    SELECT COUNT(*) FROM economy_task_quote WHERE quote_id=? AND tenant_id=? AND client_id=?
                    AND owner_jiacn=? AND task_id=? AND payer_user_id=? AND amount_wen=1
                    """,Integer.class,row.get("quoteId"),TENANT,CLIENT,OWNER,scope.taskId(),PAYER));
        }
        assertEquals(result,request(path,key,intent,OWNER,PAYER,200));
        request(path,key,intent,"other","user-other",404);
        request(path,key,Map.of("expectedTaskVersion","0","agentIds",List.of(ids.getFirst())),OWNER,PAYER,409);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_task_quote_batch",Integer.class));
        assertEquals(ids.size(),db.queryForObject("SELECT COUNT(*) FROM economy_task_quote",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge",Integer.class));
        assertUnsigned();
        return result;
    }
    void exercise()throws Exception { exercise("owner-b","owner-a"); }
    private void exercise(String leadOwner,String workerOwner)throws Exception {
        setup(leadOwner,workerOwner);startHttp();
        var detail=request("@"+taskPath(),"",null,OWNER,PAYER,200);
        assertEquals(scope.taskId(),detail.get("id")); assertEquals("open",detail.get("status")); assertEquals(initialVersion(),detail.get("taskVersion"));
        verify(details).getTask(new AgentService.TaskOwnerScope(TENANT,CLIENT,OWNER),scope.taskId());
        request("@"+taskPath(),"",null,"0",PAYER,403);
        verify(details,never()).getTask(anyString());
        var picker=request("@"+taskPath()+"/assignee-candidates?pageSize=50","",null,OWNER,PAYER,200);
        var entries=(List<Map<String,Object>>)picker.get("items");
        assertEquals(agents().size(),entries.size());
        for(String x:agents()) {
            String agent="agt_"+x.repeat(32);
            var entry=entries.stream().filter(e->agent.equals(e.get("agentId"))).findFirst().orElseThrow();
            assertEquals("Agent-"+x,entry.get("displayName"));
            assertEquals(OWNER.equals(provider(agent)),entry.get("isMine"));
            assertEquals("online",entry.get("availability"));
        }
        if(fresh){
            if(indexed) {
                assertIndexedRecommendation(false,"0");
                search.repairSkill(TENANT,CLIENT,SKILLED,publicSkills,false);
                search.refresh();
                assertIndexedRecommendation(true,"0");
            } else assertOrdinaryRecommendation(entries);
            assertIndependentQuotes(entries);
            if(indexed) {
                // Stale index entries cannot authorize a citation. Both providers remain selectable.
                InstalledPurposeHttpFixture.withdraw(db,TENANT,CLIENT);
                assertEquals(1L,search.documentCount());
                assertOrdinaryRecommendation(entries);
            }
        }
        request("@/agent/tasks/other","",null,OWNER,PAYER,403);
        // A seed task is not a marked plan yet. Neither legacy adapter may accept the canary request.
        request("@"+taskPath()+"/delivery-review-context","",null,OWNER,PAYER,404);
        request("@"+taskPath()+"/cancel","",Map.of("expectedTaskVersion",initialVersion()),OWNER,PAYER,404);
        var options=request("/options","",null,OWNER,PAYER,200);
        assertEquals(false,options.get("activePlan"));
        if (fresh) {
            assertEquals("0",options.get("taskVersion"));
            assertEquals("1",options.get("requirementRevision"));
            var files=(List<Map<String,String>>)options.get("files");
            assertEquals(2,files.size());
            for (var src:sources()) assertTrue(files.contains(Map.of("fileId",src.fileId(),"name",src.filename(),
                    "version","1","sha256",sha(src.text()))));
            for (var owner:Set.copyOf(List.of(leadOwner,workerOwner,"other"))) {
                if (!OWNER.equals(owner)) request("/options","",null,owner,"user-"+owner,404);
            }
            var other=request(CREATE,"other-create-001",Map.of("title","另一张普通单","attachments",List.of()),OWNER,PAYER,201);
            request("@/agent/tasks/"+other.get("taskId")+"/team/options","",null,OWNER,PAYER,403);
        }
        String a="agt_"+"a".repeat(32),b="agt_"+"b".repeat(32),c="agt_"+"c".repeat(32),d="agt_"+"d".repeat(32);
        if(trio) {
            var m=new HashMap<>(preview());m.remove("mode");m.remove("preferences");
            String template="campaign-trio:1", expiry=String.valueOf(System.currentTimeMillis()+(shortMandate?25000:600000));
            m.put("goals",List.of("faq","shots","social"));m.put("templateIds",List.of(template));m.put("maxTotalWen","200");m.put("leadId",b);
            m.put("feeRevision","fee1");m.put("maxMembers",3);m.put("expiresAtMs",expiry);
            m.put("allowedCandidates",List.of(Map.of("template",template,"slot","copy","agentId",b),Map.of("template",template,"slot","faq","agentId",c),Map.of("template",template,"slot","story","agentId",a)));
            m.put("replacementPolicy",Map.of("enabled",true,"alternates",List.of(Map.of("slot","story","agentId",d)),"lockedSlots",List.of("copy"),"maxChanges",1,"expiresAtMs",expiry));
            if (cancelOnly) {
                // The mandate contains two permitted choices for the same job. No alternate grants.
                var allowed=new ArrayList<>((List<Map<String,String>>)m.get("allowedCandidates"));
                allowed.add(Map.of("template",template,"slot","story","agentId",d));
                m.put("allowedCandidates",allowed);
                m.put("replacementPolicy",preview().get("replacementPolicy"));
            }
            var p=request("/mandate-previews",PREVIEW,m,OWNER,PAYER,200);m.put("scopeDigest",p.get("scopeDigest"));
            if (resident) queue.fenceHandoff();
            var mandate=request("/mandates",CONFIRM,m,OWNER,PAYER,200);assertEquals("ACTIVE",mandate.get("status"));
            assertEquals(mandate,request("/mandates",CONFIRM,m,OWNER,PAYER,200));assertEquals(2000,balance("test-wallet"));
            if (resident) {
                queue.stop();
                if (shortMandate) {
                    queue.boot(true,true);
                } else {
                    var proof=auth.currentRegisteredProof(TENANT,CLIENT,b);
                    ready.remove("channel-b"); auth.disconnect("channel-b");
                    registerDiscussion("channel-b-new",b,lead,auth.bind("channel-b-new",proof,()->true));
                    queue.boot(true,true);
                    long readyAt=System.currentTimeMillis();
                    ResidentQueue.await("runtime retry after scheduler warmup",()->db.queryForObject(
                            "SELECT COUNT(*) FROM agent_team_mandate WHERE mandate_status='ACTIVE' AND recruit_at>? AND recruit_at<expires_at",
                            Integer.class,readyAt+30000)==1);
                    assertEquals(2000,balance("test-wallet"));
                    poll(true);
                }
                ResidentQueue.await("mandate signed",()->db.queryForObject(
                        "SELECT COUNT(*) FROM agent_team_mandate WHERE mandate_status='CONSUMED'",Integer.class)==1);
                assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_allocation",Integer.class));
            } else {
                if (cancelOnly) supply("a",false,1,200);
                assertEquals(TeamWakeups.Outcome.SIGNED,recovery.process(recovery.due(TENANT,CLIENT,TeamWakeups.Kind.RECRUIT,1).getFirst()));
            }
            if (cancelOnly && !resident) {
                assertEquals(d,db.queryForObject("SELECT agent_id FROM agent_team_target WHERE plan_id=? AND slot='story'",String.class,store.run(scope).planId()));
                assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_allocation",Integer.class));
            }
            assertEquals(3,db.queryForObject("select count(*) from agent_task_member where member_status='accepted'",Integer.class));
            assertEquals(4,db.queryForObject("select count(*) from agent_task_work_item where work_type='team_plan_1'",Integer.class));
        } else {
            if (resident) {
                var frozen=manualConfirmation("test-before-stop-1");
                queue.cancelCursor();
                request("/confirmations","denied-cursor-off-1",frozen,OWNER,PAYER,503);
                assertEquals(2000,balance("test-wallet"));
                queue.boot(false,true); // Cron registered, no queue consumer: a new order must fail closed.
                request("/options","",null,OWNER,PAYER,503);
                request("/confirmations","denied-worker-off-1",frozen,OWNER,PAYER,503);
                assertEquals(2000,balance("test-wallet"));
                queue.boot(true,true);
            }
            var body=manualConfirmation(PREVIEW);
            if (fresh) {
                var selected=confirmation("recommend-preview-001",recommendedPreview());
                assertEquals(body.get("assignments"),selected.get("assignments"));
                assertUnsigned();
                body=selected;
            }
            if (policyCycle) {
                String endpoint="@/agent/"+a+"/external-service-policy";
                var deniedBody=Map.<String,Object>of("enabled",false,"expectedRevision","1");
                request(endpoint,"",null,OWNER,PAYER,404);
                request(endpoint,"not-provider-001",deniedBody,OWNER,PAYER,404);
                request(endpoint+"/request","policy-"+a+"-0",null,OWNER,PAYER,404);
                request(endpoint.replace(a,"agt_"+"f".repeat(32)),"",null,workerOwner,"user-"+workerOwner,403);
                policy(a,false,1);
                rejectStale(body,"confirm-closed-001");
                var denied=request("/previews","preview-closed-001",preview(),OWNER,PAYER,200);
                assertEquals(false,denied.get("available"));
                assertEquals(List.of("NOT_ELIGIBLE"),denied.get("reasons"));
                policy(a,true,2);
                rejectStale(body,"confirm-reopened-001");
                body=manualConfirmation("preview-reopened-001");
            }
            if (resident) queue.fenceHandoff();
            confirmOnce(body);
        }
        finishSignedOrder();
    }
    private void confirmOnce(Map<String,Object> body) throws Exception {
        var signed=request("/confirmations",CONFIRM,body,OWNER,PAYER,200);
        assertEquals(signed,request("/confirmations",CONFIRM,body,OWNER,PAYER,200));
        assertEquals(2,db.queryForObject("select count(*) from agent_task_member where member_status='accepted'",Integer.class));
        assertEquals(3,db.queryForObject("select count(*) from agent_task_work_item where work_type='team_plan_1'",Integer.class));
    }
    private void recoverStagedPair() throws Exception {
        queue.stop();
        poll();
        assertEquals(2,phase("STAGED"));
        // Do not adjust lease rows or system clocks. Both seals predate both deadlines.
        var deadlines=db.queryForList("""
                SELECT GREATEST(CAST(JSON_EXTRACT(binding_json,'$.workUntil') AS UNSIGNED),
                                CAST(JSON_EXTRACT(binding_json,'$.nativeUntil') AS UNSIGNED))
                FROM agent_team_attempt WHERE phase='STAGED'
                """,Long.class);
        assertEquals(2,deadlines.size());
        long until=Collections.max(deadlines),remaining=until-System.currentTimeMillis();
        assertTrue(remaining>0 && remaining<=65000);
        Thread.sleep(remaining+100);
        assertTrue(System.currentTimeMillis()>until);
        assertEquals(2,phase("STAGED"));
        queue.boot(true,false);
        ResidentQueue.await("staged results adopted despite dispatch stop",()->phase("ADOPTED")==2);
        assertEquals(0,phase("CLAIMED"));
        assertEquals(1840,balance("test-wallet"));
        queue.boot(true,true);
    }
    private void finishSignedOrder() throws Exception { finishSignedOrder("RECOMMENDED"); }
    private void finishSignedOrder(String expectedMode) throws Exception {
        String a="agt_"+"a".repeat(32),b="agt_"+"b".repeat(32),c="agt_"+"c".repeat(32),d="agt_"+"d".repeat(32);
        assertEquals(1,db.queryForObject("select count(*) from agent_task_execution_grant where state='ACTIVE'",Integer.class));
        if (resident) {
            if (exerciseRestart) {
                assertFalse(store.run(scope).initialized());
                queue.restartAfterLostLease();
            }
            ResidentQueue.await("init and two independent claims",()->phase("CLAIMED")==2);
        } else assertEquals(TeamWakeups.Outcome.INITIALIZED,recovery.process(recovery.due(TENANT,CLIENT,TeamWakeups.Kind.INIT,1).getFirst()));
        var snapshot=request("","",null,OWNER,PAYER,200);assertEquals("HELD",snapshot.get("holdState"));
        if (fresh) assertEquals(expectedMode,snapshot.get("mode"));
        if (cancelOnly && !dropConsumeAck) assertReconnect(b,snapshot.get("eventVersion"));
        assertEquals(trio?4:3,((List<?>)snapshot.get("nodes")).size());assertEquals("2",snapshot.get("controlVersion"));
        request("","",null,"other","other",404);request("","",null,OWNER,"other",404);
        assertEquals(trio?1800:1840,balance("test-wallet"));
        assertEquals(1,db.queryForObject("select count(*) from chat_bounty_binding where conversation_id is not null",Integer.class));
        if (policyCycle) {
            supply("a",false,1,200);
            policy(a,false,3);
            // Recheck new-order exclusions after opt-out; the signed order must still settle.
            services.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "stop-new-providers",Map.of("cyf.team.grey-policy-agent-ids","","cyf.team.supply.enabled","false")));
            assertEquals(true,request("/options","",null,OWNER,PAYER,200).get("activePlan"));
        }
        if (unbindWorker) detach(a);
        int expectedClaims=unbindWorker?1:2;
        if (!resident) tick();
        assertEquals(expectedClaims,phase("CLAIMED"));
        if (exercisePause) {
            controlPause(true,"pause-before-lease-1");
            poll();
            assertEquals(2,phase("CLAIMED"));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_team_usage",Integer.class));
            controlPause(false,"resume-before-lease-1");
        }
        if (unbindWorker) {
            assertEquals(List.of("social"),db.queryForList("SELECT node_id FROM agent_team_attempt",String.class));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_team_usage",Integer.class));
            snapshot=request("","",null,OWNER,PAYER,200);
        }
        if (dropConsumeAck) {
            // Both consumes committed, but neither runtime received authority to start its adapter.
            poll();
            assertEquals(2,phase("STARTED"));
            tick(); tick();
            assertUnresolvedCosts();
            request("@"+taskPath()+"/cancel","",Map.of("expectedTaskVersion",snapshot.get("taskVersion")),OWNER,PAYER,409);
            snapshot=request("","",null,OWNER,PAYER,200);
            assertEquals("HELD",snapshot.get("holdState"));
        }
        if (cancelOnly) {
            var data=Map.<String,Object>of("expectedTaskVersion",snapshot.get("taskVersion"));
            var receipt=request("@"+taskPath()+"/cancel","",data,OWNER,PAYER,200);
            assertEquals(receipt,request("@"+taskPath()+"/cancel","",data,OWNER,PAYER,200));
            assertEquals("cancelled",receipt.get("status"));assertEquals(2000,balance("test-wallet"));assertEquals(expectedClaims,phase("CANCELLED"));
            assertEquals("RELEASED",request("","",null,OWNER,PAYER,200).get("holdState"));
            assertEquals(0,balance("earn-agt_"+"a".repeat(32)));assertEquals(0,balance("earn-agt_"+"b".repeat(32)));
            if (dropConsumeAck) {
                tick(); tick();
                assertUnresolvedCosts();
                assertEquals(2,phase("CANCELLED"));
            }
            return;
        }
        if(trio) {
            // The lead opted out of future quotes after signing. Only the failed story seat may be repriced.
            supply("b",false,1,200);
            var original=store.run(scope);String thread=db.queryForObject("SELECT conversation_id FROM chat_bounty_binding",String.class);
            for(int i=0;i<10 && phase("SUBMITTED")==0;i++) {
                if(phase("CLAIMED")>0)poll();tick();if(phase("SUBMITTED")==0){Thread.sleep(2200);tick();}
            }
            assertEquals(1,phase("SUBMITTED"));
            var after=request("","",null,OWNER,PAYER,200);
            for(String name:List.of("generation","assignmentRevision","allocationRevision"))assertEquals(String.valueOf(Long.parseLong(snapshot.get(name).toString())+1),after.get(name),name);
            assertEquals(original.reserveTransactionId(),store.run(scope).reserveTransactionId());assertNotEquals(original.grantId(),store.run(scope).grantId());
            assertEquals(2,phase("NOT_STARTED"));
            assertEquals(thread,db.queryForObject("SELECT conversation_id FROM chat_bounty_binding",String.class));
            assertEquals(2,db.queryForObject("select count(*) from agent_team_attempt where node_id in ('social','questions')",Integer.class));
            assertEquals(trio?1800:1840,balance("test-wallet"));
        } else if (resident) {
            if(exerciseRestart) recoverStagedPair();
            else {
                poll();
                ResidentQueue.await("two adopted cards and a pending decision",()->phase("ADOPTED")==2 &&
                        db.queryForObject("SELECT COUNT(*) FROM agent_team_run WHERE task_id=? AND blocked_reason='QUESTION'",
                                Integer.class,scope.taskId())==1);
                answerConflict();
            }
            ResidentQueue.await("final claim",()->phase("CLAIMED")==1);
            poll();
            ResidentQueue.await("final submission",()->phase("SUBMITTED")==1);
            assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM agent_team_attempt",Integer.class));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_allocation",Integer.class));
        } else {
            poll();tick();assertEquals(2,phase("ADOPTED"));
            Thread.sleep(2150);tick();
            if(notice) {
                answerConflict();
                for(int turn=0;turn<4 && phase("CLAIMED")==0;turn++) { if(turn>0)Thread.sleep(2150);tick(); }
            }
            assertEquals(1,phase("CLAIMED"));
            if (exercisePause) pauseAfterFinalConsume(); else poll();
            tick();assertEquals(1,phase("SUBMITTED"));
            if (exercisePause) {
                assertEquals(true,request("","",null,OWNER,PAYER,200).get("paused"));
                assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM economy_team_usage WHERE state='SETTLED'",Integer.class));
                assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM agent_team_attempt",Integer.class));
            }
        }
        String path="@"+taskPath()+"/delivery-review-";
        var view=request(path+"context","",null,OWNER,PAYER,200);assertEquals("REVIEWING",view.get("taskState"));assertNotNull(view.get("currentDelivery"));
        request(path+"context","",null,OWNER,"other",404);
        var originalDelivery=(Map<String,Object>)view.get("currentDelivery");
        var originalPath=resultsPath(originalDelivery);
        request(originalPath,"",null,OWNER,"other",404);
        request(originalPath,"",null,"owner-b",PAYER,404);
        request(originalPath.replace("/results","X/results"),"",null,OWNER,PAYER,404);
        assertResults(originalDelivery);
        if(revise) {
            String thread=db.queryForObject("SELECT conversation_id FROM chat_bounty_binding",String.class);
            var before=request("","",null,OWNER,PAYER,200);var prev=(Map<String,Object>)view.get("currentDelivery");
            var ref=new HashMap<>(prev);ref.keySet().retainAll(Set.of("deliveryId","deliveryVersion","batchSha256"));
            var change=Map.<String,Object>of("taskId",scope.taskId(),"planId",before.get("planId"),"generation",before.get("generation"),"controlVersion",before.get("controlVersion"),"action","TEAM_REVISION_V1","targetNodeIds",List.of(wording?"merge":"shots"),"instruction",wording?"调整统一措辞":"请把分镜改为户外场景。","deliveryRef",ref);
            String endpoint="@/chat/conversations/"+thread+"/team-revisions", k="edit-story-request-01";
            var receipt=request(endpoint,k,change,OWNER,PAYER,200);assertEquals(receipt,request(endpoint+"/request",k,null,OWNER,PAYER,200));
            request(originalPath,"",null,OWNER,PAYER,404);
            if(!wording){tick();assertEquals(1,phase("CLAIMED"));poll();tick();assertEquals(3,phase("ADOPTED"));}
            Thread.sleep(2150);tick();assertEquals(1,phase("CLAIMED"));poll();tick();assertEquals(2,phase("SUBMITTED"));
            view=request(path+"context","",null,OWNER,PAYER,200);var revised=(Map<String,Object>)view.get("currentDelivery");
            assertNotEquals(prev.get("deliveryId"),revised.get("deliveryId"));
            if(wording){
                assertNotEquals(hash(prev,"social"),hash(revised,"social"));
                assertEquals(1,db.queryForObject("select count(*) from agent_team_attempt where node_id='shots'",Integer.class));
            } else {
                assertEquals(hash(prev,"social"),hash(revised,"social"));assertNotEquals(hash(prev,"shots"),hash(revised,"shots"));
            }
            assertEquals(1,db.queryForObject("select count(*) from agent_team_attempt where node_id='social'",Integer.class));
            assertEquals(thread,db.queryForObject("SELECT conversation_id FROM chat_bounty_binding",String.class));System.out.println("TEAM_REVISION_PASS");
        }
        var delivery=(Map<String,Object>)view.get("currentDelivery");var data=new HashMap<String,Object>();
        if(notice) {
            checkResults(delivery);
            assertTrue(((List<?>)request("","",null,OWNER,PAYER,200).get("allowedActions")).contains("REVISE"));
        }
        var readable=assertResults(delivery);
        assertEquals(trio?1800:1840,balance("test-wallet"));
        data.put("schemaVersion",2);data.put("decision","ACCEPT");data.put("sourceSelectors",List.of());
        for(String key:List.of("conversationId","conversationGeneration","instruction"))data.put(key,null);
        for(String key:List.of("planId","allocationRevision","allocationDigest"))data.put(key,view.get(key));
        for(String key:List.of("deliveryId","batchSha256"))data.put(key,delivery.get(key));
        data.put("expectedDeliveryVersion",delivery.get("deliveryVersion"));data.put("expectedTaskVersion",view.get("taskVersion"));data.put("expectedAssignmentRevision",view.get("assignmentRevision"));
        if (raceClose) { raceDecisions(path,delivery,data); return; }
        if (cancellationControl) assertPairEarnings(false); // Submitted results are not posted income.
        String key="accept-team-action-01";var done=request(path+"operations",key,data,OWNER,PAYER,200);
        assertEquals(done,request(path+"operations",key,data,OWNER,PAYER,200));
        assertEquals(done,request(path+"operations/request",key,null,OWNER,PAYER,200));assertEquals(done,request(path+"operations/"+done.get("operationId"),"",null,OWNER,PAYER,200));
        assertTrue(readable.equals(assertResults(delivery)),"accepted bytes must be unchanged");
        if (wording) {
            var pin=((List<Map<String,Object>>)readable.get("items")).getFirst();
            assertEquals(1,db.update("UPDATE agent_task_artifact SET content=? WHERE artifact_id=? AND artifact_version=1",
                    "tampered",pin.get("artifactId")));
            request(resultsPath(delivery),"",null,OWNER,PAYER,409);
        }
        assertEquals("CAPTURED",request("","",null,OWNER,PAYER,200).get("holdState"));
        assertEquals("completed",request("@"+taskPath(),"",null,OWNER,PAYER,200).get("status"));
        assertEquals(trio?1800:1840,balance("test-wallet"));
        assertEquals(trio?0:57,balance("earn-"+expectedWorkerAgent));assertEquals(96,balance("earn-"+b));
        if(trio){assertEquals(57,balance("earn-"+d));assertEquals(38,balance("earn-"+c));}
        assertEquals(trio?9:7,db.queryForObject("SELECT balance_wen FROM economy_account WHERE purpose='PLATFORM_FEE'",Long.class));
        if (receiptRequired) settleAcceptedCosts();
        assertEquals(0,db.queryForObject("SELECT count(*) FROM economy_team_usage WHERE state IN ('RESERVED','STARTED')",Integer.class));
    }
    @Test void pauseBlocksLeasesButDoesNotDiscardAlreadyConsumedFinal() throws Exception {
        exercisePause=true; exercise();
    }
    private void controlPause(boolean pause,String key) throws Exception {
        var before=request("","",null,OWNER,PAYER,200);
        assertEquals(!pause,before.get("paused"));
        var data=new HashMap<String,Object>();
        for (String field:List.of("planId","generation","controlVersion")) data.put(field,before.get(field));
        data.put("action",pause?"PAUSE_NEW":"RESUME");
        var ack=request("/controls",key,data,OWNER,PAYER,200);
        assertEquals(ack,request("/controls",key,data,OWNER,PAYER,200));
        var after=request("","",null,OWNER,PAYER,200);
        assertEquals(ack.get("controlVersion"),after.get("controlVersion"));
        assertEquals(pause,after.get("paused"));
        assertEquals(1840,balance("test-wallet"));
    }
    private void pauseAfterFinalConsume() throws Exception {
        finalUpload=true;
        try (var executor=Executors.newSingleThreadExecutor()) {
            var worker=executor.submit(()->{poll();return true;});
            try {
                assertTrue(uploadArrived.await(35,TimeUnit.SECONDS),"no final output request");
                assertEquals(1,phase("STARTED"));
                assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_usage WHERE final_node=1 AND state='STARTED'",Integer.class));
                controlPause(true,"pause-after-final-1");
            } finally { continueUpload.countDown(); }
            assertTrue(worker.get(40,TimeUnit.SECONDS));
            assertEquals(1,phase("STAGED"));
        }
    }
    @Test void failedSecondPayoutThenConcurrentAcceptanceRevisionAndCancellation() throws Exception {
        raceClose=true;
        exercise();
    }
    private void raceDecisions(String path,Map<String,Object> delivery,Map<String,Object> accept) throws Exception {
        String key="accept-contested-001", editKey="revise-contested-001";
        String thread=db.queryForObject("SELECT conversation_id FROM chat_bounty_binding",String.class);
        String revise="@/chat/conversations/"+thread+"/team-revisions", cancel="@"+taskPath()+"/cancel";
        var before=request("","",null,OWNER,PAYER,200);
        assertTrue(((List<?>)before.get("allowedActions")).containsAll(List.of("ACCEPT","REVISE","CANCEL")));
        var ref=new HashMap<>(delivery);ref.keySet().retainAll(Set.of("deliveryId","deliveryVersion","batchSha256"));
        var change=Map.<String,Object>of("taskId",scope.taskId(),"planId",before.get("planId"),"generation",before.get("generation"),
                "controlVersion",before.get("controlVersion"),"action","TEAM_REVISION_V1","targetNodeIds",List.of("merge"),
                "instruction","调整统一措辞","deliveryRef",ref);
        var stop=Map.<String,Object>of("expectedTaskVersion",before.get("taskVersion"));
        request(path+"operations",key,accept,OWNER,PAYER,503);
        assertEquals(2,payoutAttempts.get());
        checkFunds("HELD");
        var unchanged=request(path+"context","",null,OWNER,PAYER,200);
        assertEquals(delivery,unchanged.get("currentDelivery"));
        assertEquals(before.get("taskVersion"),unchanged.get("taskVersion"));
        request(path+"operations/request",key,null,OWNER,PAYER,404);

        var go=new java.util.concurrent.CyclicBarrier(3);
        var okOrConflict=Set.of(200,409);
        List<Reply> replies;
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(3)) {
            var attempts=List.<java.util.concurrent.Callable<Reply>>of(
                    ()->exchange(path+"operations",key,accept,OWNER,PAYER,okOrConflict),
                    ()->exchange(cancel,"",stop,OWNER,PAYER,okOrConflict),
                    ()->exchange(revise,editKey,change,OWNER,PAYER,okOrConflict));
            var futures=attempts.stream().map(call->pool.submit(()->{
                go.await(10,TimeUnit.SECONDS);
                return call.call();
            })).toList();
            replies=new ArrayList<>();
            for(var f:futures) replies.add(f.get(45,TimeUnit.SECONDS));
        }
        assertEquals(1,replies.stream().filter(r->r.status()==200).count());
        String outcome;
        if (replies.get(0).status()==200) {
            outcome="CAPTURED";
            assertEquals(replies.get(0).body(),request(path+"operations/request",key,null,OWNER,PAYER,200));
            assertEquals(replies.get(0).body(),request(path+"operations",key,accept,OWNER,PAYER,200));
            assertEquals(4,payoutAttempts.get());
        } else if (replies.get(1).status()==200) {
            outcome="RELEASED";
            assertEquals(replies.get(1).body(),request(cancel,"",stop,OWNER,PAYER,200));
            assertEquals(2,payoutAttempts.get());
        } else {
            outcome="HELD";
            assertEquals(replies.get(2).body(),request(revise+"/request",editKey,null,OWNER,PAYER,200));
            assertNotEquals(before.get("generation"),request("","",null,OWNER,PAYER,200).get("generation"));
            request(resultsPath(delivery),"",null,OWNER,PAYER,404);
            assertEquals(2,payoutAttempts.get());
        }
        checkFunds(outcome);
        System.out.println("TEAM_CLOSE_RACE_PASS "+outcome);
    }
    private void checkFunds(String state) throws Exception {
        assertEquals(state,request("","",null,OWNER,PAYER,200).get("holdState"));
        boolean paid="CAPTURED".equals(state), refunded="RELEASED".equals(state);
        assertEquals(refunded?2000:1840,balance("test-wallet"));
        assertEquals(paid?57:0,balance("earn-"+expectedWorkerAgent));
        assertEquals(paid?96:0,balance("earn-agt_"+"b".repeat(32)));
        assertEquals(paid?7:0,db.queryForObject("SELECT COALESCE(SUM(balance_wen),0) FROM economy_account WHERE purpose='PLATFORM_FEE'",Long.class));
        String bounty=" FROM economy_escrow WHERE business_type='BOUNTY' AND business_id=?";
        assertEquals(paid?160:0,db.queryForObject("SELECT captured_wen"+bounty,Long.class,scope.taskId()));
        assertEquals(refunded?160:0,db.queryForObject("SELECT refunded_wen"+bounty,Long.class,scope.taskId()));
        assertEquals(1+installationEscrows.size(),db.queryForObject("SELECT COUNT(*) FROM economy_escrow",Integer.class));
        assertEquals(paid||refunded?1:0,db.queryForObject("SELECT COUNT(*) FROM economy_team_terminal",Integer.class));
        int entries=paid?4:refunded?2:1;
        assertEquals(entries,db.queryForObject("SELECT COUNT(*) FROM economy_transaction WHERE business_id=?",Integer.class,scope.taskId()));
        if(installationEscrows.isEmpty()) assertEquals(entries,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
    }
    @AfterEach void stopHttp() throws Exception {
        try {
            if(queue!=null) queue.close();
            if(search!=null) search.close();
        }
        finally {
            stopServer();
            if(services!=null)services.close();
        }
    }
    private void stopServer() throws Exception {
        if(httpServer!=null){httpServer.stop();httpServer.destroy();httpServer=null;}
        if(httpContext!=null){httpContext.close();httpContext=null;}
    }
    private static String hash(Map<String,Object> delivery,String purpose) {
        return ((List<Map<String,Object>>)delivery.get("items")).stream().filter(m->purpose.equals(m.get("purpose"))).findFirst().orElseThrow().get("contentHash").toString();
    }
    private void answerConflict() throws Exception {
        var before=request("","",null,OWNER,PAYER,200);
        System.out.println("NOTICE_PENDING status="+before.get("status")+" reason="+before.get("blockedReason"));
        assertEquals("HELD",before.get("holdState"));assertEquals("QUESTION",before.get("blockedReason"));
        assertTrue(((List<?>)before.get("allowedActions")).contains("ANSWER"));
        assertFalse(before.containsKey("deliveryRef"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_team_attempt WHERE node_id='merge'",Integer.class));
        var q=(Map<String,Object>)before.get("question");assertNotNull(q);
        assertEquals(List.of("merge"),q.get("affectedNodeIds"));
        var fields=(List<Map<String,Object>>)q.get("fields");assertEquals(1,fields.size());
        var field=fields.getFirst();assertEquals("location",field.get("fieldId"));
        var options=(List<Map<String,String>>)field.get("options");
        assertEquals(List.of("A厅","B厅"),options.stream().map(o->o.get("label")).sorted().toList());
        var choice=options.stream().filter(o->"A厅".equals(o.get("label"))).findFirst().orElseThrow();
        var answer=Map.<String,Object>of("planId",before.get("planId"),"generation",before.get("generation"),
                "controlVersion",before.get("controlVersion"),"questionId",q.get("questionId"),"basisDigest",q.get("basisDigest"),
                "choices",List.of(Map.of("fieldId",field.get("fieldId"),"optionId",choice.get("optionId"))));
        String key="notice-answer-request-01";
        var receipt=request("/answers",key,answer,OWNER,PAYER,200);
        assertEquals("COMMITTED",receipt.get("state"));
        assertEquals(receipt,request("/answers",key,answer,OWNER,PAYER,200));
        assertEquals(receipt.get("decisionId"),db.queryForObject("""
                SELECT CAST(m.id AS CHAR) FROM chat_team_message a JOIN chat_message m ON a.message_id=m.id
                WHERE a.action_name='TEAM_ANSWER_V1' AND m.sender_type='user'
                """,String.class));
        var after=request("","",null,OWNER,PAYER,200);
        assertEquals(receipt.get("controlVersion"),after.get("controlVersion"));
        assertFalse(after.containsKey("question"));assertFalse(((List<?>)after.get("allowedActions")).contains("ANSWER"));
        assertEquals("HELD",after.get("holdState"));
        System.out.println("NOTICE_ANSWER_PASS location=A厅/B厅 selected=A厅 replay=one_user_message");
    }
    private String resultsPath(Map<String,Object> delivery) {
        return "@"+taskPath()+"/team/deliveries/"+delivery.get("deliveryId")+"/results";
    }
    private Map<String,Object> assertResults(Map<String,Object> delivery) throws Exception {
        var data=request(resultsPath(delivery),"",null,OWNER,PAYER,200);
        assertEquals(Set.of("schema","taskId","deliveryId","items"),data.keySet());
        assertEquals("team-2",data.get("schema")); assertEquals(scope.taskId(),data.get("taskId"));
        assertEquals(delivery.get("deliveryId"),data.get("deliveryId"));
        var expected=new HashMap<Object,Map<String,Object>>();
        for (var row:(List<Map<String,Object>>)delivery.get("items"))
            if ("RESULT".equals(row.get("displayRole"))) expected.put(row.get("artifactId"),row);
        assertEquals(trio?3:2,expected.size());
        for (var row:(List<Map<String,Object>>)data.get("items")) {
            assertEquals(Set.of("artifactId","artifactVersion","contentHash","purpose","text"),row.keySet());
            var pin=expected.remove(row.get("artifactId")); assertNotNull(pin);
            for(String field:List.of("artifactVersion","contentHash","purpose")) assertEquals(pin.get(field),row.get(field));
            assertEquals(pin.get("contentHash"),sha((String)row.get("text")));
        }
        assertTrue(expected.isEmpty()); return data;
    }
    private void checkResults(Map<String,Object> delivery) {
        var expected=Map.of("notice","活动通知："+time+"，A厅，纸质书，报名码。",
                "basis","bring：纸质书（未变更）\nlocation：A厅（用户裁决）\nregistration：报名码（确认变更）\ntime："+time+"（确认变更）");
        var items=(List<Map<String,Object>>)delivery.get("items");
        assertEquals(3,items.size());
        for(var item:items) {
            String port=(String)item.get("purpose");
            if("manifest".equals(port))continue;
            assertEquals("RESULT",item.get("displayRole"));
            String content=db.queryForObject("SELECT content FROM agent_task_artifact WHERE artifact_id=? AND artifact_version=?",
                    String.class,item.get("artifactId"),item.get("artifactVersion"));
            assertTrue(expected.get(port).equals(content),port);assertEquals(sha(content),item.get("contentHash"));
        }
        assertEquals(List.of("basis","manifest","notice"),items.stream().map(i->(String)i.get("purpose")).sorted().toList());

    }
    private void assertUnresolvedCosts() {
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_team_attempt",Integer.class));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM economy_team_usage WHERE state='STARTED' AND actual_micros IS NULL",Integer.class));
        assertEquals(2000L,db.queryForObject("SELECT SUM(pending_micros) FROM economy_team_day",Long.class));
        assertEquals(0L,db.queryForObject("SELECT SUM(spent_micros) FROM economy_team_day",Long.class));
    }
    @Test void lostConsumeReceiptDoesNotReplayOrClearUnknownCostsOnCancel() throws Exception {
        dropConsumeAck=true; cancelOnly=true; exercise();
    }
    @Test void acceptedResultsKeepPendingCostsUntilTrustedReceipts() throws Exception {
        receiptRequired=true; exercise();
    }
    private void settleAcceptedCosts() throws Exception {
        var executions=db.queryForList("SELECT execution_id FROM economy_team_usage WHERE state='STARTED' AND actual_micros IS NULL ORDER BY execution_id",String.class);
        assertEquals(3,executions.size());
        assertEquals(3000L,db.queryForObject("SELECT SUM(pending_micros) FROM economy_team_day",Long.class));
        assertEquals(0L,db.queryForObject("SELECT SUM(spent_micros) FROM economy_team_day",Long.class));
        for(int i=0;i<executions.size();i++) {
            String execution=executions.get(i),call="synthetic-final-"+i;
            long amount=300L+i;
            String proof=sha(call+":"+execution+":"+amount);
            assertEquals(TeamMeterReconciliation.Result.APPLIED,access.root(scope,
                    root->meter.reconcile(scope.billing(),execution,call,proof,amount)));
            assertEquals(TeamMeterReconciliation.Result.REPLAYED,access.root(scope,
                    root->meter.reconcile(scope.billing(),execution,call,proof,amount)));
        }
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM economy_team_meter_receipt",Integer.class));
        assertEquals(0L,db.queryForObject("SELECT SUM(pending_micros) FROM economy_team_day",Long.class));
        assertEquals(903L,db.queryForObject("SELECT SUM(spent_micros) FROM economy_team_day",Long.class));
        assertEquals(0,db.queryForObject("SELECT tripped FROM economy_team_control",Integer.class));
        assertEquals("CAPTURED",request("","",null,OWNER,PAYER,200).get("holdState"));
        assertEquals(1840,balance("test-wallet"));
    }
    @Test void lateSyntheticReceiptDoesNotChargeCancelledBuyerOrReopenExecution() throws Exception {
        receiptRequired=true;
        dropConsumeAck=true; cancelOnly=true; exercise();
        var executions=db.queryForList("SELECT execution_id FROM economy_team_usage ORDER BY execution_id",String.class);
        assertEquals(2,executions.size());
        // Synthetic internal final bill for one ambiguous consume. No runtime/API can attest it.
        String execution=executions.getFirst(),call="synthetic-meter-call-1",proof=sha(call+":"+execution+":1100");
        var result=access.root(scope,root->meter.reconcile(scope.billing(),execution,call,proof,1100));
        assertEquals(TeamMeterReconciliation.Result.APPLIED,result);
        var repeated=access.root(scope,root->meter.reconcile(scope.billing(),execution,call,proof,1100));
        assertEquals(TeamMeterReconciliation.Result.REPLAYED,repeated);
        assertThrows(cn.jia.economy.task.TaskBillingException.class,()->access.root(scope,
                root->meter.reconcile(scope.billing(),executions.getLast(),call,proof,1100)));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_meter_receipt",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_usage WHERE state='STARTED' AND actual_micros IS NULL",Integer.class));
        assertEquals(1000L,db.queryForObject("SELECT SUM(pending_micros) FROM economy_team_day",Long.class));
        assertEquals(1100L,db.queryForObject("SELECT SUM(spent_micros) FROM economy_team_day",Long.class));
        assertEquals(1,db.queryForObject("SELECT tripped FROM economy_team_control",Integer.class));
        assertEquals("RELEASED",request("","",null,OWNER,PAYER,200).get("holdState"));
        assertEquals(2000,balance("test-wallet"));
        assertEquals(2,phase("CANCELLED"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_team_attempt",Integer.class));
    }
    @Test void residentRecoveryAndSettlement()throws Exception{resident=true;exerciseRestart=true;exercise();}
    @Test void residentShortMandateAfterRestart()throws Exception{shortMandate=true;resident=true;trio=true;cancelOnly=true;exercise();}
    @Test void residentMandateAfterLeadReconnect()throws Exception{resident=true;trio=true;cancelOnly=true;exercise();}
    @Test void delegatedReplacement()throws Exception{trio=true;exercise();}
    @Test void delegatedCancellation()throws Exception{trio=true;cancelOnly=true;exercise();}
    private void assertNoRecommendedTeam(String reason) throws Exception {
        var page=request("/previews","auto-preview-"+reason,recommendedPreview(),OWNER,PAYER,200);
        assertEquals(false,page.get("available"),reason);
        assertEquals(List.of("NOT_ELIGIBLE"),page.get("reasons"),reason);
    }
    @Test void ordinaryOrderBoundDisplayRequiresExactExecutorAndDisappearsOnDetach() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");
        long binding=binding(SKILLED);
        assertEquals(new AgentRuntimeDao.BoundDisplay("Agent-b","online"),rt.findBoundDisplay(TENANT,CLIENT,lead,SKILLED,binding));
        assertNull(rt.findBoundDisplay("T22GREY",CLIENT,lead,SKILLED,binding));
        assertNull(rt.findBoundDisplay(TENANT,"Client",lead,SKILLED,binding));
        assertNull(rt.findBoundDisplay(TENANT,CLIENT,"Owner-b",SKILLED,binding));
        assertNull(rt.findBoundDisplay(TENANT,CLIENT,worker,SKILLED,binding));
        assertNull(rt.findBoundDisplay(TENANT,CLIENT,lead,SKILLED.toUpperCase(Locale.ROOT),binding));
        assertNull(rt.findBoundDisplay(TENANT,CLIENT,lead,SKILLED,binding+1));
        detach(SKILLED);
        assertNull(rt.findBoundDisplay(TENANT,CLIENT,lead,SKILLED,binding));
        assertUnsigned();
    }
    @Test void ordinaryOrderCandidateAuthorityRequiresExactOwnerPartitionAndTask() throws Exception {
        fresh=true;notice=true;
        var meta=new AgentTaskMetaDaoImpl();setup("owner-b","owner-a",meta);
        String id=scope.taskId();
        assertTrue(meta.existsInOwnerScope(TENANT,CLIENT,OWNER,id));
        assertFalse(meta.existsInOwnerScope("T22GREY",CLIENT,OWNER,id));
        assertFalse(meta.existsInOwnerScope(TENANT,"Client",OWNER,id));
        assertFalse(meta.existsInOwnerScope(TENANT,CLIENT,"Buyer",id));
        assertFalse(meta.existsInOwnerScope(TENANT,CLIENT,OWNER,"0"+id));
        assertThrows(IllegalArgumentException.class,()->meta.existsInOwnerScope(TENANT,CLIENT,OWNER,id+" "));
        assertThrows(IllegalArgumentException.class,()->meta.existsInOwnerScope(TENANT,CLIENT,"0",id));
        assertUnsigned();
    }
    @Test void ordinaryOrderSkillOwnerReadAndLockUseSameIdentity() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");
        var actor=new Actor("user-owner-b",TENANT,CLIENT,"owner-b");
        long version=skillVersions.readOwned(actor,SKILLED);
        assertEquals(1L,version);
        assertEquals(version,skillVersions.requireOwned(actor,SKILLED,version,true));
        var wrongLogin=new Actor("user-owner-a",TENANT,CLIENT,"owner-b");
        assertThrows(cn.jia.agent.hosting.HostingRentApplicationException.class,
                ()->skillVersions.requireOwned(wrongLogin,SKILLED,null,false));
        var other=new Actor("user-owner-a",TENANT,CLIENT,"owner-a");
        var denied=assertThrows(AgentServiceImpl.AgentBizException.class,
                ()->skillVersions.requireOwned(other,SKILLED,null,false));
        assertEquals(cn.jia.agent.common.AgentErrorConstants.AGENT_FORBIDDEN,denied.getCode());
        assertEquals(version,skillVersions.readOwned(actor,SKILLED));
        assertEquals(List.of(TENANT),db.queryForList("SELECT tenant_id FROM agent_skill_agent_version",String.class));
        assertUnsigned();
    }
    @Test void ordinaryOrderStaleSupplyBindingHidesOnlyObsoleteTerms() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        String path=supplyPath("a"), list=path.substring(0,path.lastIndexOf('/')), subject="user-"+worker;
        var current=request(path,"",null,worker,subject,200);
        assertEquals(List.of(current),request(list,"",null,worker,subject,200).get("items"));
        String key="cyf.team.supply.approvals";
        var env=services.getEnvironment();
        var rows=new ObjectMapper().readTree(env.getRequiredProperty(key));
        for (var row:rows) if ("approved-a".equals(row.path("approvalId").asText()))
            ((tools.jackson.databind.node.ObjectNode)row).put("bindingId","99");
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("retired",Map.of(key,rows.toString())));
        request(path,"",null,worker,subject,404);
        request(list,"",null,lead,"user-"+lead,404);
        assertEquals(List.of(),request(list,"",null,worker,subject,200).get("items"));
        request(path,"stale-supply-request",Map.of("approvalDigest",current.get("approvalDigest"),
                "expectedRevision","0","accepted",true),worker,subject,404);
        request(supplyPath("b"),"",null,lead,"user-"+lead,200);
        env.getPropertySources().remove("retired");
        assertEquals(List.of(current),request(list,"",null,worker,subject,200).get("items"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer",Integer.class));
        assertUnsigned();
    }
    @Test void ordinaryOrderNamedRouteNeedsCurrentDiscussionReceiptEvenWhenIdsAreReused() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        String id=SECOND_AGENT,session="channel-a";
        var proof=auth.currentRegisteredProof(TENANT,CLIENT,id);
        var subject=new TaskDeliberationRuntimeLookup.Scope(TENANT,CLIENT,worker,id);
        java.util.function.Predicate<AgentRuntimeAuthenticationService.RecommendationChannel> discussion=
                channel->ready.readyForRecommendation(subject,channel.sessionId(),channel);
        assertTrue(auth.matchesCurrentChannel(proof,discussion));
        var prior=auth.currentChannelIdentity(proof);
        assertTrue(auth.matchesObservedChannel(proof.scope(),prior,discussion));
        var observed=new java.util.concurrent.atomic.AtomicReference<AgentRuntimeAuthenticationService.RecommendationChannel>();
        assertFalse(auth.matchesCurrentChannel(proof,channel->{
            observed.set(channel);
            assertTrue(discussion.test(channel));
            auth.disconnect(session);
            auth.bind(session,proof,()->true);
            return true;
        }));
        assertNull(observed.get().sessionId());
        assertTrue(ready.ready(subject),"generic readiness alone still sees the same session id");
        assertFalse(auth.matchesCurrentChannel(proof,discussion));
        registerDiscussion(session,id,worker,auth.bind(session,proof,()->true));
        assertTrue(auth.matchesCurrentChannel(proof,discussion));
        assertFalse(auth.matchesObservedChannel(proof.scope(),prior,discussion));
        assertTrue(auth.matchesObservedChannel(proof.scope(),auth.currentChannelIdentity(proof),discussion));
        var manual=request("/previews","manual-no-native-declaration",preview(),OWNER,PAYER,200);
        assertEquals(false,manual.get("available"));
        assertEquals(List.of("NOT_ELIGIBLE"),manual.get("reasons"));
        assertNoRecommendedTeam("no-native-declaration");
        assertUnsigned();
    }
    @Test void liveDiscussionIsNotEnoughToClaimATeamRoute() throws Exception {
        setup("owner-b","owner-a");startHttp(false);
        String id="agt_"+"a".repeat(32);
        var executor=new TaskDeliberationRuntimeLookup.Scope(TENANT,CLIENT,worker,id);
        assertTrue(ready.ready(executor));
        var undeclared=request("/previews","preview-no-boot-001",preview(),OWNER,PAYER,200);
        assertEquals(false,undeclared.get("available"));
        assertEquals(List.of("NOT_ELIGIBLE"),undeclared.get("reasons"));
        supply("a",true,0,409);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_team_capability",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer",Integer.class));
        publishTeam();
        var old=manualConfirmation(PREVIEW);
        // Same installation, boot and valid Proof, but a different live WebSocket.
        var proof=auth.currentRegisteredProof(TENANT,CLIENT,id);
        ready.remove("channel-a");
        auth.disconnect("channel-a");
        registerDiscussion("channel-a-reconnected",id,worker,auth.bind("channel-a-reconnected",proof,()->true));
        assertEquals(proof,auth.currentRegisteredProof(TENANT,CLIENT,id));
        assertTrue(ready.ready(executor));
        var staleChannel=request("/previews","preview-new-channel-001",preview(),OWNER,PAYER,200);
        assertEquals(false,staleChannel.get("available"));
        assertEquals(List.of("NOT_ELIGIBLE"),staleChannel.get("reasons"));
        assertNoRecommendedTeam("new-channel");
        rejectStale(old,"confirm-new-channel-001");
        poll(true);
        var other="agt_"+"b".repeat(32);
        var observedIds=new HashSet<String>();
        auth.observeBoundChannels(TENANT,CLIENT,Map.of(id,binding(id)+1,other,binding(other)),(p,ch)->observedIds.add(p.scope().agentId()));
        assertEquals(Set.of(other),observedIds);
        // Reusing the wire ID and declaring native work again cannot revive a previous discussion receipt.
        auth.disconnect("channel-a-reconnected");
        var replacement=auth.bind("channel-a-reconnected",proof,()->true);
        poll(true);
        assertNoRecommendedTeam("stale-discussion");
        var manual=request("/previews","manual-stale-discussion",preview(),OWNER,PAYER,200);
        assertEquals(false,manual.get("available"));
        assertEquals(List.of("NOT_ELIGIBLE"),manual.get("reasons"));
        registerDiscussion("channel-a-reconnected",id,worker,replacement);
        assertEquals(true,request("/previews","auto-preview-renewed",recommendedPreview(),OWNER,PAYER,200).get("available"));
        old=manualConfirmation("preview-renewed-channel-001");
        var environment=services.getEnvironment();
        String providers="cyf.team.grey-policy-agent-ids";
        environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("remove-provider",
                Map.of(providers,"agt_"+"b".repeat(32))));
        assertFalse(environment.getProperty(providers).contains(id));
        rejectStale(old,"confirm-removed-owner-001");
        var removed=request("/previews","preview-removed-owner-001",preview(),OWNER,PAYER,200);
        assertEquals(false,removed.get("available"));
        assertNoRecommendedTeam("removed-provider");
        environment.getPropertySources().remove("remove-provider");
        String flag="cyf.team.native-promotion";
        environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("stop-promotion",Map.of(flag,"false")));
        assertEquals("false",environment.getProperty(flag));
        assertTrue(ready.ready(executor));
        assertNoRecommendedTeam("disabled-route");
        rejectStale(old,"confirm-disabled-route-001");
        environment.getPropertySources().remove("stop-promotion");
        assertEquals("true",environment.getProperty(flag));
        for(String mismatch:List.of("wrong-host","wrong-protocol")) {
            boolean host=mismatch.equals("wrong-host");
            assertEquals(1,db.update("""
                    UPDATE agent_team_capability SET capability_revision=?,route_digest=?
                    WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND agent_id=? AND binding_id=? AND template_id=?
                    """,host?"team-node-1":"legacy",TeamNativeService.routeDigest("rti_"+"a".repeat(32),host?"other-host":"host-a"),
                    TENANT,CLIENT,worker,id,binding(id),template()));
            assertTrue(ready.ready(executor));
            var page=request("/previews","preview-"+mismatch,preview(),OWNER,PAYER,200);
            assertEquals(false,page.get("available")); assertEquals(List.of("NOT_ELIGIBLE"),page.get("reasons"));
            assertNoRecommendedTeam(mismatch);
            assertEquals(2000,balance("test-wallet"));
        }
    }
    @Test void materialDetachedAfterPreviewCannotBeSignedByReusingTheOldHash() throws Exception {
        setup("owner-b","owner-a");startHttp();
        var old=manualConfirmation(PREVIEW);
        assertEquals(1,db.update("""
                UPDATE agent_personal_workspace_task_file_link SET link_state='DETACHED',detached_at=?,relation_revision=2
                WHERE owner_jiacn=? AND task_id=? AND file_id='file-brand' AND tenant_id=? AND client_id=? AND link_state='ACTIVE'
                """,System.currentTimeMillis(),OWNER,scope.taskId(),TENANT,CLIENT));
        rejectStale(old,"confirm-unlinked-001");
        request("/previews","preview-unlinked-001",preview(),OWNER,PAYER,409);
    }
    @Test void differentProvidersCanAcceptFirstOffersConcurrently() throws Exception {
        concurrentFirstOffers(false);
    }
    @Test void oneProvidersEarningsRefusalRollsBackOnlyTheirFirstOffer() throws Exception {
        concurrentFirstOffers(true);
    }
    @Test void oneOwnerCannotPublishTwoFirstOffersWithOneKey() throws Exception {
        fresh=true;notice=true;setup("owner-a","owner-a");startHttp(false);
        var service=simultaneousPublication();
        var pending=firstConsents(service);
        String winner=null;
        try (var pool=Executors.newFixedThreadPool(2)) {
            var results=pending.stream().map(c->pool.submit(()->c.publish(service))).toList();
            for (int i=0;i<results.size();i++) {
                var c=pending.get(i);
                try {
                    var saved=results.get(i).get(25,TimeUnit.SECONDS);
                    assertNull(winner);winner=c.agent();
                    assertEquals(saved,c.receipt(service));
                } catch (ExecutionException conflict) {
                    // Both passed the absence check. The receipt PK must roll back the losing append.
                    assertInstanceOf(org.springframework.dao.DuplicateKeyException.class,conflict.getCause());
                    assertEquals(404,assertThrows(TeamFailure.class,()->c.receipt(service)).status());
                    assertEquals("KEY_REUSED",assertThrows(TeamFailure.class,()->c.publish(service)).code());
                }
            }
        }
        assertNotNull(winner);
        assertPublishedBy(List.of(winner));
        assertUnsigned();
    }
    private void assertPublishedBy(List<String> agents) {
        for (String table:List.of("agent_team_capability","economy_team_offer","agent_team_supply_receipt"))
            assertEquals(agents,db.queryForList("SELECT agent_id FROM "+table+" ORDER BY agent_id",String.class),table);
    }
    private TeamSupplyService simultaneousPublication() {
        // Storage boundary only: the test evidence never goes into the HTTP application or a node.
        var arrived=new CyclicBarrier(2);
        var evidence=mock(TeamSupplyService.Evidence.class);
        when(evidence.verifiedRoute(any(),eq(template()))).thenAnswer(call->{
            arrived.await(10,TimeUnit.SECONDS);
            return HASH;
        });
        var local=new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        local.registerSingleton("evidence",evidence);
        return transactional(new TeamSupplyService(db,services.getEnvironment(),identities,hosting,
                local.getBeanProvider(TeamSupplyService.Evidence.class),
                services.getBeanProvider(cn.jia.economy.task.TeamOfferPublication.class),
                services.getBeanProvider(cn.jia.economy.task.TeamEarnings.class)),TeamSupplyService.class);
    }
    private static final String FIRST_OFFER_KEY="provider-first-offer-01";
    private record Consent(AgentTaskExecutionGrantService.Scope owner,String agent,String approval,String digest) {
        Map<String,Object> publish(TeamSupplyService service) {
            return service.write(owner,agent,approval,FIRST_OFFER_KEY,digest,0,true);
        }
        Map<String,Object> receipt(TeamSupplyService service) {
            return service.receipt(owner,agent,approval,FIRST_OFFER_KEY);
        }
    }
    private List<Consent> firstConsents(TeamSupplyService service) {
        var consents=new ArrayList<Consent>();
        for (String x:agents()) {
            String agent="agt_"+x.repeat(32), approval="approved-"+x;
            var owner=new AgentTaskExecutionGrantService.Scope(TENANT,CLIENT,provider(agent));
            var terms=service.terms(owner,agent,approval);
            assertEquals("0",terms.get("revision"));
            consents.add(new Consent(owner,agent,approval,(String)terms.get("approvalDigest")));
        }
        return consents;
    }
    private Reply recentEarnings(String agent,String actor,int expected) throws Exception {
        return exchange("@/agent/"+agent+"/team-supply","",null,actor,actor.equals(OWNER)?PAYER:"user-"+actor,
                Set.of(expected),List.of("recent-earnings"));
    }
    // Stored settlement, real HTTP reads. No native admission, execution, delivery or HTTP signature is implied.
    @Test void twoProvidersReadOnlyTheirOwnPostedSplitAfterWithdrawal() throws Exception {
        fresh=true;notice=true;reversePair=true;setup("owner-b","owner-a");startHttp(false);
        var publisher=simultaneousPublication();
        var providers=publishFirstOffers(publisher,false);
        var change=providers.getFirst();var base=providers.getLast();
        var reader=services.getBean(TeamSupplyService.class);
        String path=supplyPath("a"), list=path.substring(0,path.lastIndexOf('/')), user="user-"+worker;
        var offers=request(list,"",null,worker,user,200);
        assertEquals(Set.of("agentId","items"),offers.keySet());
        var view=List.of("recent-earnings");
        exchange(list,"",null,worker,user,Set.of(400),List.of("unknown"));
        exchange(list,"",null,worker,user,Set.of(400),List.of("recent-earnings","recent-earnings"));
        exchange(list,FIRST_OFFER_KEY,null,worker,user,Set.of(400),view);
        exchange(path,"",null,worker,user,Set.of(400),view);
        exchange(path+"/request",FIRST_OFFER_KEY,null,worker,user,Set.of(400),view);
        exchange(path,"supply-with-view-01",Map.of("approvalDigest",change.digest(),"expectedRevision","1","accepted",false),
                worker,user,Set.of(400),view);
        assertEquals(offers,request(list,"",null,worker,user,200));
        var held=reservePair(scope,providers);
        var other=reservePair(otherOrder,providers);
        assertNotEquals(held.reserveTransactionId(),other.reserveTransactionId());
        assertEquals(1680,balance("test-wallet"));
        for (var c:providers) assertTrue(reader.earnings(c.owner(),c.agent(),null,1).rows().isEmpty());
        var refund=access.root(otherOrder,root->money.release(otherOrder.billing()));
        assertEquals(TeamBilling.State.RELEASED,refund.state());
        assertEquals(refund,access.root(otherOrder,root->money.release(otherOrder.billing())));
        for (var c:providers) {
            assertTrue(reader.earnings(c.owner(),c.agent(),null,1).rows().isEmpty());
            assertEquals(Map.of("agentId",c.agent(),"recentEarnings",List.of()),recentEarnings(c.agent(),provider(c.agent()),200).body());
            publisher.write(c.owner(),c.agent(),c.approval(),"stop-new-offers-01",c.digest(),1,false);
        }
        java.util.function.Supplier<TeamBilling.Receipt> settle=()->access.root(scope,root->money.captureSplit(
                scope.billing(),held.allocationRevision(),held.allocationDigest(),"storage-delivery",1,HASH));
        var paid=settle.get();
        assertEquals(TeamBilling.State.CAPTURED,paid.state());assertEquals(paid,settle.get());
        assertEquals(1840,balance("test-wallet"));
        assertEquals(7,db.queryForObject("SELECT balance_wen FROM economy_account WHERE purpose='PLATFORM_FEE'",Long.class));
        assertPairEarnings(true);
        detach(base.agent());
        recentEarnings(base.agent(),lead,404);
        assertEquals(404,assertThrows(TeamFailure.class,()->reader.earnings(base.owner(),base.agent(),null,1)).status());
        assertEquals(57L,reader.earnings(change.owner(),change.agent(),null,1).rows().getFirst().netWen());
    }
    private TeamBilling.Receipt reservePair(TeamScope order,List<Consent> providers) {
        var base=providers.getLast();var change=providers.getFirst();
        var members=List.of(new TeamBilling.Member("base",base.agent(),lead,binding(base.agent())),
                new TeamBilling.Member("change",change.agent(),worker,binding(change.agent())));
        return access.root(order,root->{
            var quote=money.quote(order.billing(),PAYER,template(),sha(order.taskId()),members,Long.MAX_VALUE);
            return money.hold(order.billing(),PAYER,quote.quoteId(),quote.planDigest());
        });
    }
    // Storage settlement and real HTTP reads only; never use this publisher to authorize a team in the HTTP canary.
    @Test void pairedRefundAfterSettlementPreservesOriginalSplitAndPayerLedger() throws Exception {
        fresh=true;notice=true;cancellationControl=true;setup("owner-b","owner-a");startHttp(false);
        var providers=publishFirstOffers(simultaneousPublication(),false);
        var client=new PointClient(walletReads);
        var first=reservePair(scope,providers);
        assertPairEarnings(false);
        var paid=access.root(scope,root->money.captureSplit(scope.billing(),first.allocationRevision(),first.allocationDigest(),
                "storage-delivery",1,HASH));
        assertEquals(TeamBilling.State.CAPTURED,paid.state());
        var posted=assertPairEarnings(true);
        client.wallet(OWNER,PAYER,1840,0);
        var second=reservePair(otherOrder,providers);
        client.wallet(OWNER,PAYER,1680,160);
        assertEquals(posted,assertPairEarnings(true));
        var refund=access.root(otherOrder,root->money.release(otherOrder.billing()));
        assertEquals(TeamBilling.State.RELEASED,refund.state());
        assertEquals(refund,access.root(otherOrder,root->money.release(otherOrder.billing())));
        assertPairedTerminals(client,first.reserveTransactionId(),second.reserveTransactionId());
        assertEquals(posted,assertPairEarnings(true));
    }
    private void assertPairedTerminals(PointClient client,String paid,String returned) throws Exception {
        assertNotEquals(paid,returned);
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM economy_team_terminal",Integer.class));
        for(var order:List.of(scope,otherOrder)) {
            boolean settled=order.equals(scope);
            String state=settled?"CAPTURED":"RELEASED";
            assertEquals(1,db.queryForObject("""
                    SELECT COUNT(*) FROM economy_task_charge c JOIN economy_team_terminal t
                      ON t.tenant_id=c.tenant_id AND t.client_id=c.client_id AND t.reserve_id=c.reserve_transaction_id
                    JOIN economy_escrow e ON e.tenant_id=c.tenant_id AND e.client_id=c.client_id
                      AND e.business_id=c.task_id AND e.business_type='BOUNTY'
                    WHERE c.tenant_id=? AND c.client_id=? AND c.owner_jiacn=? AND c.task_id=? AND c.payer_user_id=?
                      AND c.amount_wen=160 AND c.reserve_transaction_id=? AND c.state=? AND t.outcome=c.state
                      AND c.terminal_transaction_id IS NOT NULL AND e.payer_account_id='test-wallet'
                      AND e.gross_wen=160 AND e.captured_wen=? AND e.refunded_wen=?
                    """,Integer.class,TENANT,CLIENT,OWNER,order.taskId(),PAYER,settled?paid:returned,state,
                    settled?160:0,settled?0:160));
            var entries=db.queryForList("SELECT business_type FROM economy_transaction WHERE business_id=? ORDER BY business_type",
                    String.class,order.taskId());
            assertEquals(settled?List.of("CAPTURE_FEE","PAY_AGENT","PAY_AGENT","RESERVE_BOUNTY")
                    :List.of("REFUND_BOUNTY","RESERVE_BOUNTY"),entries);
        }
        assertEquals(7,db.queryForObject("SELECT balance_wen FROM economy_account WHERE purpose='PLATFORM_FEE'",Long.class));
        client.wallet(OWNER,PAYER,1840,0);
        client.verifyPayerLedger(3);
    }
    // Compare only the owner-visible data across orders, not the per-request envelope ID.
    private Map<String,Map<String,Object>> assertPairEarnings(boolean paid) throws Exception {
        var snapshot=new HashMap<String,Map<String,Object>>();
        var reader=services.getBean(TeamSupplyService.class);
        for (var agent:List.of(SKILLED,SECOND_AGENT)) {
            var owner=new AgentTaskExecutionGrantService.Scope(TENANT,CLIENT,provider(agent));
            var peer=new AgentTaskExecutionGrantService.Scope(TENANT,CLIENT,agent.equals(SKILLED)?worker:lead);
            var reply=recentEarnings(agent,provider(agent),200);
            snapshot.put(agent,reply.body());
            var page=reader.earnings(owner,agent,null,1);
            assertNull(page.nextCursor());assertEquals(paid?1:0,page.rows().size());
            if(paid) {
                var row=page.rows().getFirst();assertEquals("POSTED",row.status());
                assertEquals(agent.equals(SKILLED)?96L:57L,row.netWen());assertEquals(balance("earn-"+agent),row.netWen());
                var expected=Map.of("agentId",agent,"recentEarnings",List.of(Map.of("postedAt",row.postedAt(),"status","POSTED",
                        "net",Map.of("amountMinor",Long.toString(row.netWen()),"currency","WEN"))));
                assertEquals(new ObjectMapper().valueToTree(expected),reply.envelope().path("data"));
                if (agent.equals(SECOND_AGENT)) {
                    try (var input=getClass().getResourceAsStream("/team/recent-earnings.json")) {
                        var fixture=new ObjectMapper().readTree(Objects.requireNonNull(input));
                        ((tools.jackson.databind.node.ObjectNode)fixture).put("requestId",reply.envelope().path("requestId").asText());
                        ((tools.jackson.databind.node.ObjectNode)fixture.at("/data/recentEarnings/0")).put("postedAt",row.postedAt());
                        assertEquals(fixture,reply.envelope());
                    }
                }
            } else assertEquals(Map.of("agentId",agent,"recentEarnings",List.of()),reply.body());
            assertEquals(404,assertThrows(TeamFailure.class,()->reader.earnings(peer,agent,null,1)).status());
            for (var denied:List.of(agent.equals(SKILLED)?worker:lead,OWNER)) {
                var failure=recentEarnings(agent,denied,404).envelope();
                assertEquals("TEAM_NOT_FOUND",failure.path("code").asText());assertTrue(failure.path("data").isNull());
            }
        }
        return snapshot;
    }
    private void concurrentFirstOffers(boolean rejectFirst) throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        var service=simultaneousPublication();
        var consents=publishFirstOffers(service,rejectFirst);
        var first=consents.getFirst();var second=consents.getLast();
        assertPublishedBy(rejectFirst?List.of(second.agent()):List.of(first.agent(),second.agent()));
        try (var pool=Executors.newFixedThreadPool(2)) {
            var start=new CyclicBarrier(2);
            Callable<Map<String,Object>> withdraw=()->{
                start.await(10,TimeUnit.SECONDS);
                return service.write(second.owner(),second.agent(),second.approval(),"provider-withdraw-01",second.digest(),1,false);
            };
            var a=pool.submit(withdraw);var b=pool.submit(withdraw);
            var withdrawn=a.get(25,TimeUnit.SECONDS);
            assertEquals(withdrawn,b.get(25,TimeUnit.SECONDS));
            assertEquals("2",withdrawn.get("revision"));assertEquals(false,withdrawn.get("accepted"));
        }
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer WHERE agent_id=?",Integer.class,second.agent()));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_team_supply_receipt WHERE agent_id=?",Integer.class,second.agent()));
        assertEquals(rejectFirst?"0":"1",service.terms(first.owner(),first.agent(),first.approval()).get("revision"));
        assertUnsigned();
    }
    private List<Consent> publishFirstOffers(TeamSupplyService service,boolean rejectFirst) throws Exception {
        var consents=firstConsents(service);
        var first=consents.getFirst();var second=consents.getLast();
        if (rejectFirst) assertEquals(1,db.update("UPDATE economy_team_eligibility SET funds_class='RESTRICTED' "
                +"WHERE owner_type='AGENT' AND owner_id=?",first.agent()));
        try (var pool=Executors.newFixedThreadPool(2)) {
            var results=consents.stream().map(c->pool.submit(()->c.publish(service))).toList();
            for (int i=0;i<results.size();i++) {
                var c=consents.get(i);var result=results.get(i);
                if (i==0 && rejectFirst) {
                    var error=assertThrows(ExecutionException.class,()->result.get(25,TimeUnit.SECONDS));
                    assertEquals("PLAN_STALE",assertInstanceOf(TeamFailure.class,error.getCause()).code());
                    assertEquals(404,assertThrows(TeamFailure.class,()->c.receipt(service)).status());
                    continue;
                }
                var saved=result.get(25,TimeUnit.SECONDS);
                assertEquals("1",saved.get("revision"));assertEquals(true,saved.get("accepted"));
                assertEquals(saved,c.receipt(service));
                assertEquals(saved,c.publish(service));
            }
        }
        assertEquals(404,assertThrows(TeamFailure.class,()->service.receipt(first.owner(),second.agent(),second.approval(),FIRST_OFFER_KEY)).status());
        return consents;
    }
    @Test void invalidEarningsRollBackSupplyBeforeProviderRetriesOriginal() throws Exception {
        setup("owner-b","owner-a"); startHttp(false);
        String id="agt_"+"a".repeat(32);
        poll(true);
        String update="UPDATE economy_team_eligibility SET funds_class=? WHERE owner_type='AGENT' AND owner_id=?";
        assertEquals(1,db.update(update,"RESTRICTED",id));
        supply("a",true,0,409);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_team_capability",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer",Integer.class));
        request(supplyPath("a")+"/request","supply-request-a-0",null,worker,"user-"+worker,404);
        assertEquals(1,db.update(update,"SYNTHETIC_UNRESTRICTED",id));
        supply("a",true,0,200);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_team_capability",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer",Integer.class));
    }
    @Test void withdrawnSupplyCannotBeRevivedByReplayOrReapproval() throws Exception {
        setup("owner-b","owner-a"); startHttp();
        String path=supplyPath("a"), subject="user-"+worker;
        var old=manualConfirmation(PREVIEW);
        assertEquals(old.get("quoteId"),request("/operations/request",PREVIEW,null,OWNER,PAYER,200).get("quoteId"));
        var config=services.getEnvironment().getPropertySources();
        config.addFirst(new org.springframework.core.env.MapPropertySource("pause-supply",Map.of("cyf.team.supply.enabled","false")));
        assertEquals("false",services.getEnvironment().getProperty("cyf.team.supply.enabled"));
        request("/options","",null,OWNER,PAYER,503);
        request("/previews","preview-while-off-01",preview(),OWNER,PAYER,503);
        request("/confirmations","confirm-while-off-01",old,OWNER,PAYER,503);
        request("/operations/request",PREVIEW,null,OWNER,PAYER,409);
        assertEquals(2000,balance("test-wallet"));
        config.remove("pause-supply");
        String key="supply-request-a-0";
        var terms=request(path,"",null,worker,subject,200);
        String list=path.substring(0,path.lastIndexOf('/'));
        assertEquals(List.of(terms),request(list,"",null,worker,subject,200).get("items"));
        request(list,"",null,OWNER,PAYER,404);
        var original=Map.<String,Object>of("approvalDigest",terms.get("approvalDigest"),"expectedRevision","0","accepted",true);
        var first=request(path+"/request",key,null,worker,subject,200);
        request(path,"",null,OWNER,PAYER,404);
        request(path+"/request",key,null,OWNER,PAYER,404);
        request(path,"foreign-request-001",original,OWNER,PAYER,404);
        var tampered=new HashMap<>(original); tampered.put("grossWen","1");
        request(path,"change-price-001",tampered,worker,subject,400);
        tampered.remove("grossWen"); tampered.put("accepted",false);
        request(path,key,tampered,worker,subject,409);
        supply("a",false,1,200);
        assertEquals(first,request(path,key,original,worker,subject,200));
        assertEquals(false,request(path,"",null,worker,subject,200).get("accepted"));
        assertEquals(false,request("/previews","withdrawn-preview-01",preview(),OWNER,PAYER,200).get("available"));
        rejectStale(old,"withdrawn-confirm-01");
        supply("a",true,2,200);
        request("/operations/request",PREVIEW,null,OWNER,PAYER,409);
        request("/previews",PREVIEW,preview(),OWNER,PAYER,409);
        rejectStale(old,"withdrawn-confirm-02");
        manualConfirmation("renewed-preview-01");
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer",Integer.class));
    }
    @Test void twoOwnedWithoutPublicOptIn()throws Exception{cancelOnly=true;exercise(OWNER,OWNER);}
    @Test void ownLeadExternalWorker()throws Exception{cancelOnly=true;exercise(OWNER,"owner-b");}
    @Test void externalLeadOwnWorker()throws Exception{cancelOnly=true;exercise("owner-b",OWNER);}
    @Test void sameExternalProviderDistinctEarnings()throws Exception{exercise("owner-b","owner-b");}
    @Test void closingAndReopeningInvalidatesOnlyUnsignedOffer()throws Exception{policyCycle=true;exercise();}
    @Test void detachedWorkerCannotClaimButBuyerCanCancel()throws Exception{cancelOnly=true;unbindWorker=true;exercise();}
    @Test void manualCancellation()throws Exception{cancelOnly=true;exercise();}
    @Test void onlyStoryboard()throws Exception{revise=true;exercise();}
    @Test void onlyFinal()throws Exception{revise=true;wording=true;exercise();}
    @Test void ordinaryOrderConfirmedScopeRepricesWithoutAssignment() throws Exception { confirmedScopeRepricing(); }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cyf.capabilityEsPort",matches="[0-9]+")
    void indexedOrdinaryLexicalEvidenceRequiresTaskContentNotFieldLabels() throws Exception {
        indexed=true;fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        assertIndexedRecommendation(false,"0");
        String path="@"+taskPath(), edit=path+"/requirements/edit";
        var attachments=request(edit,"",null,OWNER,PAYER,200).get("attachments");
        // The skill mentions 事项. It must match the buyer's words, not the template prefix 事项:.
        request(edit,"lexical-explicit",Map.of("title","整理事项","description","","attachments",attachments,
                "expectedTaskVersion","0","expectedRequirementRevision","1"),OWNER,PAYER,200);
        assertIndexedRecommendation(false,"1");
        request(edit,"lexical-unrelated",Map.of("title","翻译菜单","description","","attachments",attachments,
                "expectedTaskVersion","1","expectedRequirementRevision","2"),OWNER,PAYER,200);
        var result=request(path+"/recommend","",Map.of("expectedTaskVersion","2"),OWNER,PAYER,200);
        assertEquals("DEGRADED",result.get("state"));
        assertEquals("LEXICAL_ONLY",result.get("retrievalMode"));
        assertEquals(true,result.get("candidateSetComplete"));
        var rows=(List<Map<String,Object>>)result.get("recommendations");
        assertEquals(2,rows.size());
        assertEquals(0,rows.stream().filter(row->!List.of().equals(row.get("evidence"))).count());
        assertEquals(0,search.encodes.get());
        assertUnsigned();
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cyf.capabilityEsPort",matches="[0-9]+")
    void indexedOrdinaryConfirmedScope() throws Exception { indexed=true;confirmedScopeRepricing(); }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cyf.capabilityEsPort",matches="[0-9]+")
    void indexedOrdinaryManagedInstallToSignedQuote(@org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        try(var peer=new cn.jia.chat.handler.SkillManagementNodePeer(root)) {
            skillPeer=peer;
            signWithManagedSkill();
            assertTrue(peer.call(Map.of("op","replay")).stream().noneMatch(row->"result".equals(row.get("kind"))),
                    "All committed receipts must retire the Runtime journal entries");
        }
    }
    // With a delivery launcher, refusal is a failed acceptance run, not a successful single-agent test.
    private static String pairedDeliveryNode(int admitted,String discovery,String delivery) throws java.io.IOException {
        if (delivery==null) {
            if (admitted==2) throw new IllegalStateException("CYF_TEAM_DELIVERY_NODE_BIN required before team confirmation");
            return null;
        }
        if (admitted!=2) throw new IllegalStateException("Both providers must be admitted for delivery");
        Path executable=Path.of(delivery);
        if (!executable.isAbsolute() || !Files.isRegularFile(executable) || !Files.isExecutable(executable)
                || Files.isSameFile(executable,Path.of(discovery)))
            throw new IllegalStateException("Delivery requires a separate controlled launcher");
        return delivery;
    }
    @Test void dualInstallCannotSubstituteDiscoveryOrSingleRefundForDelivery(@org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        var read=Files.createFile(root.resolve("discovery"));
        var execute=Files.createFile(root.resolve("delivery"));
        assertTrue(read.toFile().setExecutable(true,true));assertTrue(execute.toFile().setExecutable(true,true));
        var alias=Files.createSymbolicLink(root.resolve("alias"),read);
        for (int accepted:List.of(0,1)) {
            assertNull(pairedDeliveryNode(accepted,read.toString(),null));
            assertThrows(IllegalStateException.class,()->pairedDeliveryNode(accepted,read.toString(),execute.toString()));
        }
        assertThrows(IllegalStateException.class,()->pairedDeliveryNode(2,read.toString(),null));
        for (var invalid:List.of(read,alias,root,root.resolve("missing")))
            assertThrows(IllegalStateException.class,()->pairedDeliveryNode(2,read.toString(),invalid.toString()));
        assertEquals(execute.toString(),pairedDeliveryNode(2,read.toString(),execute.toString()));
    }
    // Two quotes for the same cold order. Only an explicit choice may start work or reserve funds.
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cyf.capabilityEsPort",matches="[0-9]+")
    void indexedShortOrderAcrossTwoOwnerInstalls(@org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        try(var first=new cn.jia.chat.handler.SkillManagementNodePeer(root)) {
            skillPeer=first;
            resident=true;indexed=true;fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
            firstSkillSweep=nextSkillSweep();
            String id=submitHallTask("short",QUICK_NOTICE,List.of()),path="@/agent/tasks/"+id;
            var ids=List.of(SECOND_AGENT,SKILLED);
            var original=Map.<String,Object>of("expectedTaskVersion","0","agentIds",ids);
            var cold=request(path+"/quotes","short-cold",original,OWNER,PAYER,200);
            assertQuickFallback(cold);
            verifyHallSelection(id,"0","short-cold",cold,0);
            var product=management.publish(pricing.spec);
            String installation=installFirstProvider(product);
            search.awaitScheduledIndex(true);
            var other=Files.createTempDirectory(httpDirectory,"second-provider");
            try(var second=new cn.jia.chat.handler.SkillManagementNodePeer(other)) {
                installSecondProvider(product,installation,second,other,2);
                installationEscrows=db.queryForList("SELECT * FROM economy_escrow WHERE business_type='SKILL_ORDER'");
                assertEquals(2,installationEscrows.size());
                pricing.publishBaseline(new org.springframework.transaction.support.TransactionTemplate(transactions),
                        "inline",new java.math.BigDecimal("0.12"));
                var matched=request(path+"/quotes","short-matched",original,OWNER,PAYER,200);
                assertQuickFallback(matched);
                verifyHallSelection(id,"0","short-matched",matched,2);
                confirmInline(path,"short",QUICK_NOTICE);
                request(path+"/quotes","short-stale",original,OWNER,PAYER,409);
                assertEquals(cold,request(path+"/quotes","short-cold",original,OWNER,PAYER,200));
                var priced=request(path+"/quotes","short-priced",Map.of("expectedTaskVersion","1","agentIds",ids),OWNER,PAYER,200);
                verifyHallSelection(id,"1","short-priced",priced,2);
                var offers=(List<Map<String,Object>>)priced.get("quotes");assertEquals(2,offers.size());
                for(int i=0;i<ids.size();i++) assertPublishedPrice(offers.get(i),ids.get(i),id,4);
                assertNotEquals(offers.getFirst().get("quoteId"),offers.getLast().get("quoteId"));
                assertUnsigned();
                assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge",Integer.class));

                // Same order, not a preassigned replacement. Both relays run before the buyer decides.
                discussionRelay.onApplicationReady(null);
                sender.onApplicationReady(null);
                var client=new PointClient();
                client.wallet(OWNER,PAYER,2000,0);
                var submitted=submitSecondProviderText(client,id,QUICK_NOTICE,offers.getFirst());
                client.wallet(OWNER,PAYER,1996,4);
                assertPairEarnings(false);
                acceptSubmittedText(client,submitted);
                readDeliveryFiles(client,submitted); // Both original hashes still hold after acceptance and replay.
                client.wallet(OWNER,PAYER,1996,0);
                client.verifyPayerLedger(1);
                client.verifyInstallLedger();
                assertPairEarnings(false);
                assertEquals(List.of("CAPTURE_TASK","RESERVE_BOUNTY"),db.queryForList(
                        "SELECT business_type FROM economy_transaction WHERE business_id=? ORDER BY business_type",String.class,id));
                assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_task_execution_grant WHERE task_id=?",Integer.class,id));
                for(String table:List.of("agent_team_run","economy_team_allocation","economy_team_terminal"))
                    assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
                System.out.println("SHORT_DELIVERY matched=2 selected=1 otherFrames=0 capturedWen=4 balance=1996 teamCredits=0");
            }
        }
    }
    // Separate owned ES fixture: both installs must be live before discovery on the original open two-input order.
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cyf.capabilityEsPort",matches="[0-9]+")
    void indexedOrdinaryDualInstallBeforeTeamPreview(@org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        try(var first=new cn.jia.chat.handler.SkillManagementNodePeer(root)) {
            skillPeer=first;
            String delivery=System.getenv("CYF_TEAM_DELIVERY_NODE_BIN");
            cancellationControl=delivery!=null;
            resident=true;indexed=true;fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
            firstSkillSweep=nextSkillSweep();
            var cold=verifyColdHall();
            var product=management.publish(pricing.spec);
            String installation=installFirstProvider(product);
            var pair=confirmAndPrice();
            String id=scope.taskId(),path="@"+taskPath();
            assertEquals(id,cold.get("taskId"));
            verifyHallSelection(id,"after-baseline",pair.result(),true);
            Path other=Files.createTempDirectory(httpDirectory,"second-provider");
            try(var second=new cn.jia.chat.handler.SkillManagementNodePeer(other)) {
                installSecondProvider(product,installation,second,other,2);
                installationEscrows=db.queryForList("SELECT * FROM economy_escrow WHERE business_type='SKILL_ORDER'");
                assertEquals(2,installationEscrows.size());
                assertUnsigned();
                var ids=List.of(SECOND_AGENT,SKILLED);
                var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",ids);
                var batch=request(path+"/quotes","dual-pair",intent,OWNER,PAYER,200);
                verifyHallSelection(id,"1","dual-pair",batch,2);
                var prices=(List<Map<String,Object>>)batch.get("quotes");assertEquals(2,prices.size());
                for(int i=0;i<ids.size();i++) assertPublishedPrice(prices.get(i),ids.get(i),id,7);
                assertNotEquals(prices.getFirst().get("quoteId"),prices.getLast().get("quoteId"));
                assertEquals(prices.getFirst().get("recommendationId"),prices.getLast().get("recommendationId"));
                var confirmed=discoverBeforeAssignment(pair);
                assertUnsigned();
                assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge",Integer.class));
                assertBothInstalled(request(path+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,200),ids);
                assertEquals(pair.result(),request(path+"/quotes","after-baseline",intent,OWNER,PAYER,200));
                assertEquals(batch,request(path+"/quotes","dual-pair",intent,OWNER,PAYER,200));
                var client=new PointClient();client.wallet(OWNER,PAYER,2000,0);
                System.out.println("DUAL_PAIR inputs=2 installs=2 matched=2 wen=7,7 admitted="+confirmed.size()+" previews=2 grants=0 held=0");
                assertPairEarnings(false);
                deliveryNode=pairedDeliveryNode(confirmed.size(),System.getenv("CYF_GSS_NODE_BIN"),delivery);
                if(deliveryNode==null) {
                    verifyExplicitSingleAfterRefusal(client,id,prices.getLast());
                    assertPairEarnings(false);
                    System.out.println("DUAL_PAIR_EARNINGS posted=0 peerDenied=2");
                } else {
                    // Prove this launcher can announce both sessions with empty inboxes before reserving funds.
                    poll(true);
                    assertUnsigned();
                    var offer=confirmationFields(request("/operations/request","observed-route-RECOMMENDED",null,OWNER,PAYER,200));
                    assertEquals(preview().get("preferences"),offer.get("assignments"));
                    for(var price:prices) assertNotEquals(price.get("quoteId"),offer.get("quoteId"));
                    finishPricedTeam(offer);
                    client.wallet(OWNER,PAYER,1840,0);
                    var posted=assertPairEarnings(true);
                    cancelOtherPairedOrder(client,offer,posted);
                    assertEquals(posted,assertPairEarnings(true));
                    System.out.println("DUAL_PAIR_EARNINGS posted=2 peerDenied=2 netWen=96,57 feeWen=7");
                    System.out.println("DUAL_PAIR_CANCEL distinct=1 heldWen=160 refundedWen=160 replay=1 providerDenied=2 payerRows=3");
                }
                assertSkillPayment(SKILLED,"skill-wallet");assertSkillPayment(SECOND_AGENT,"second-wallet");
                for(var peer:List.of(first,second)) assertTrue(peer.call(Map.of("op","replay")).stream().noneMatch(row->"result".equals(row.get("kind"))));
            }
        }
    }
    // Same installed providers and wallet. Only the second, manually confirmed order is cancelled.
    private void cancelOtherPairedOrder(PointClient client,Map<String,Object> paid,
                                        Map<String,Map<String,Object>> posted) throws Exception {
        var original=store.run(scope);
        String id=otherOrder.taskId(),path="@/agent/tasks/"+id;
        assertNull(store.run(otherOrder));
        assertEquals("open",request(path,"",null,OWNER,PAYER,200).get("status"));
        poll(true);
        var manual=preview();
        var offer=confirmationFields(request(path+"/team/previews","refund-preview",manual,OWNER,PAYER,200));
        assertEquals(manual.get("preferences"),offer.get("assignments"));
        assertEquals(paid.get("assignments"),offer.get("assignments"));
        for (String field:List.of("quoteId","planId")) assertNotEquals(paid.get(field),offer.get(field));
        client.wallet(OWNER,PAYER,1840,0);
        var signed=request(path+"/team/confirmations","refund-confirm",offer,OWNER,PAYER,200);
        assertEquals(signed,request(path+"/team/confirmations","refund-confirm",offer,OWNER,PAYER,200));
        ResidentQueue.await("second order has its own two claims",()->db.queryForObject(
                "SELECT COUNT(*) FROM agent_team_attempt WHERE task_id=? AND phase='CLAIMED' AND active=1",Integer.class,id)==2);
        var held=store.run(otherOrder);
        assertEquals(offer.get("planId"),held.planId());
        assertNotEquals(original.reserveTransactionId(),held.reserveTransactionId());
        var view=request(path+"/team","",null,OWNER,PAYER,200);
        assertEquals("HELD",view.get("holdState"));
        var command=Map.<String,Object>of("expectedTaskVersion",view.get("taskVersion"));
        for(String actor:List.of(lead,worker)) request(path+"/cancel","",command,actor,"user-"+actor,404);
        client.wallet(OWNER,PAYER,1680,160);
        assertEquals(posted,assertPairEarnings(true));
        var cancelled=request(path+"/cancel","",command,OWNER,PAYER,200);
        assertEquals(id,cancelled.get("taskId"));assertEquals("cancelled",cancelled.get("status"));
        assertEquals(cancelled,request(path+"/cancel","",command,OWNER,PAYER,200));
        assertEquals("RELEASED",request(path+"/team","",null,OWNER,PAYER,200).get("holdState"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_team_attempt WHERE task_id=? AND phase='CANCELLED' AND active=0",Integer.class,id));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM agent_task_work_item WHERE task_id=? AND status='cancelled'",Integer.class,id));
        assertEquals("REVOKED",db.queryForObject("SELECT state FROM agent_task_execution_grant WHERE task_id=?",String.class,id));
        assertEquals(original,store.run(scope));
        assertEquals("completed",request("@"+taskPath(),"",null,OWNER,PAYER,200).get("status"));
        assertPairedTerminals(client,original.reserveTransactionId(),held.reserveTransactionId());
        client.verifyInstallLedger();
    }
    private void verifyExplicitSingleAfterRefusal(PointClient client,String id,Map<?,?> price) throws Exception {
        client.confirm(id,"explicit-after-team-refusal",price,2,7);
        client.wallet(OWNER,PAYER,1993,7);
        var detail=request("@"+taskPath(),"",null,OWNER,PAYER,200);
        var command=Map.<String,Object>of("expectedTaskVersion",detail.get("taskVersion"));
        String cancel=taskPath()+"/cancel";
        var receipt=client.call(cancel,null,command,OWNER,PAYER,200,"E0");
        assertEquals("cancelled",receipt.path("status").asText());
        assertEquals(receipt,client.call(cancel,null,command,OWNER,PAYER,200,"E0"));
        client.wallet(OWNER,PAYER,2000,0);
        assertEquals("RELEASED",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,id));
        for(String table:List.of("agent_team_run","economy_team_allocation"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        System.out.println("DUAL_PAIR_SINGLE explicit=1 heldWen=7 refundedWen=7 replay=1 runs=0 allocations=0");
    }
    private final Set<String> inlineQueryTitles=ConcurrentHashMap.newKeySet();
    private static final String QUICK_NOTICE="读书会通知：本周六下午两点在二楼集合。";
    private static final String INLINE_NOTICE="核对通知：读书会由周五改到周六";
    private static final String BACKLOG_NOTICE="核对读书会通知：改为周日下午";
    private static final String LIVE_NOTICE="核对通知：读书会改到二楼";
    // HallDraftEditor derives the short title from the only text field filled by the user.
    private String submitHallTask(String key,String instruction,List<Map<String,String>> inputs) throws Exception {
        String hall="@/agent/hall/",submitKey=key+"-submit";
        int prior=db.queryForObject("SELECT COUNT(*) FROM agent_task_meta",Integer.class);
        var fields=Map.<String,Object>of("kind","TASK_CREATE","originRef","juyiting",
                "title",instruction,"instruction",instruction,"inputs",inputs);
        if (!inputs.isEmpty()) request(hall+"drafts",key+"-other",fields,"other","user-other",422);
        var draft=request(hall+"drafts",key+"-notice",fields,OWNER,PAYER,201);
        assertEquals("EDITING",draft.get("state"));assertEquals("1",draft.get("revision"));
        var saved=(Map<?,?>)draft.get("editableFields");
        assertEquals(instruction,saved.get("instruction"));assertEquals(inputs,saved.get("inputs"));
        assertEquals(prior,db.queryForObject("SELECT COUNT(*) FROM agent_task_meta",Integer.class));
        String path=hall+"drafts/"+draft.get("draftId")+"/submit";
        var command=Map.<String,Object>of("expectedRevision",draft.get("revision"),"authorizationAcknowledgement",true);
        var receipt=request(path,submitKey,command,OWNER,PAYER,202);
        assertNull(receipt.get("execution"));
        assertEquals(receipt,request(hall+"submissions/request",submitKey,null,OWNER,PAYER,200));
        request(hall+"submissions/request",submitKey,null,"other","user-other",404);
        // Server idempotency under duplicate delivery, not an automatic retry by the browser.
        assertEquals(receipt,request(path,submitKey,command,OWNER,PAYER,202));
        assertEquals(prior+1,db.queryForObject("SELECT COUNT(*) FROM agent_task_meta",Integer.class));
        if(inputs.isEmpty())inlineQueryTitles.add("事项: "+instruction);
        var created=(Map<?,?>)receipt.get("task");
        assertEquals("0",created.get("taskVersion"));
        return (String)created.get("taskId");
    }
    // Same provider and installation, but no attachments, prior scope, team allowlist or inherited price.
    private Map<String,Object> verifyInlineNotice(Object originalQuote) throws Exception {
        String id=submitHallTask("inline",INLINE_NOTICE,List.of()),path="@/agent/tasks/"+id;
        assertNotEquals(scope.taskId(),id);
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM agent_task_meta",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_personal_workspace_task_file_link WHERE task_id=?",Integer.class,id));
        request(path+"/team/options","",null,OWNER,PAYER,403);
        assertRanked(request(path+"/recommend","",Map.of("expectedTaskVersion","0"),OWNER,PAYER,200),true);
        assertEquals(2,search.encodes.get());
        confirmInline(path,"inline",INLINE_NOTICE);
        String quotes=path+"/quotes";
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",List.of("agt_"+"a".repeat(32),SKILLED));
        var before=request(quotes,"inline-before",intent,OWNER,PAYER,200);
        var row=(Map<?,?>)((List<?>)before.get("quotes")).getLast();
        assertEquals("FIXED_FALLBACK",((Map<?,?>)row.get("estimateSummary")).get("method"));
        pricing.publishBaseline(new org.springframework.transaction.support.TransactionTemplate(transactions),"inline",new java.math.BigDecimal("0.12"));
        var after=request(quotes,"inline-after",intent,OWNER,PAYER,200);
        var priced=assertScopedPrice(after,id,4);
        assertNotEquals(originalQuote,priced.get("quoteId"));
        assertEquals(before,request(quotes,"inline-before",intent,OWNER,PAYER,200));
        verifyHallSelection(id,"inline-after",after,true);
        assertUnsigned();return after;
    }
    // The user selects the offered item and explicitly confirms the unchanged acceptance draft.
    private void confirmInline(String path,String key,String text) throws Exception {
        String edit=path+"/requirements/edit";
        var view=request(edit+"?includeScopeOptions=true","",null,OWNER,PAYER,200);
        assertEquals(text,view.get("title"));assertEquals(List.of(),view.get("attachments"));assertNull(view.get("confirmedScope"));
        var option=(Map<?,?>)((List<?>)view.get("scopeOptions")).getFirst();
        var item=Map.of("itemId",UUID.randomUUID().toString(),"capabilityId",option.get("capabilityId"),"capabilityVersion",option.get("capabilityVersion"),
                "parameters",Map.of(),"deliverables",Map.of(),"inputRefs",List.of(),"dependsOn",List.of());
        var confirmation=Map.of("schemaVersion","CONFIRMED_SCOPE_V1","workItems",List.of(item),"acceptanceText",view.get("description"));
        assertEquals(text,view.get("description"));
        var command=new HashMap<String,Object>(Map.of("title",view.get("title"),"description","","attachments",List.of(),
                "expectedTaskVersion","0","expectedRequirementRevision","1","scopeConfirmation",confirmation));
        request(edit,key+"-confirm",command,OWNER,PAYER,400); // Removing all text and materials is not a scope edit.
        command.put("description",view.get("description"));
        var saved=request(edit,key+"-confirm",command,OWNER,PAYER,200);
        assertEquals(text,saved.get("description"));
        assertEquals(confirmation,saved.get("confirmedScope"));assertEquals("1",saved.get("taskVersion"));
    }
    // Read the same task version a user sees after confirming scope. Export only synthetic
    // public discovery and budget responses, never HTTP headers, draft contents or files.
    private void verifyHallSelection(String id,String key,Map<String,Object> expected,boolean matched) throws Exception {
        verifyHallSelection(id,"1",key,expected,matched);
    }
    private void verifyHallSelection(String id,String version,String key,Map<String,Object> expected,boolean matched) throws Exception {
        verifyHallSelection(id,version,key,expected,matched?1:0);
    }
    private void verifyHallSelection(String id,String version,String key,Map<String,Object> expected,int matches) throws Exception {
        String path="@/agent/tasks/"+id;
        var detail=request(path,"",null,OWNER,PAYER,200);
        assertEquals(id,detail.get("id"));assertEquals("open",detail.get("status"));
        assertEquals(version,detail.get("taskVersion"));
        int beforePicker=ownershipReads.get();
        var candidates=exchange(path+"/assignee-candidates?pageSize=50","",null,OWNER,PAYER,Set.of(200));
        assertEquals(1,ownershipReads.get()-beforePicker);
        var rows=(List<Map<String,Object>>)candidates.body().get("items");
        assertEquals(2,rows.size());
        for (var row:rows) assertEquals(false,row.get("isMine"));
        var ids=rows.stream().map(row->(String)row.get("agentId")).sorted().toList();
        int beforeRanking=ownershipReads.get(), roots=fullRootReads.get(), shared=sharedRootReads.get();
        var ranked=exchange(path+"/recommend","",Map.of("expectedTaskVersion",version),OWNER,PAYER,Set.of(200));
        assertEquals(2,ownershipReads.get()-beforeRanking,"initial and final candidate authority");
        assertEquals(2,sharedRootReads.get()-shared,"initial and final locked task snapshots");
        assertEquals(2,fullRootReads.get()-roots,"no extra full task read for discovery");
        System.out.println("HALL_AUTHORITY picker=1 ranking=2 shared=2 extraFull=0");
        if (matches==2) assertBothInstalled(ranked.body(),ids);
        else if (matches==1) assertRanked(ranked.body(),true);
        else assertEquals("NO_MATCH",ranked.body().get("state"));
        for(var item:(List<Map<String,Object>>)ranked.body().get("recommendations")) {
            var agent=(Map<?,?>)item.get("agent");
            assertEquals(false,agent.get("boundToMe"));assertEquals(false,agent.get("canOperate"));
            assertEquals(List.of(),agent.get("abilities"));
        }
        var priced=exchange(path+"/quotes",key,Map.of("expectedTaskVersion",version,"agentIds",ids),OWNER,PAYER,Set.of(200));
        assertEquals(expected,priced.body());
        for (var reply:List.of(ranked,priced)) {
            assertEquals(id,reply.body().get("taskId"));assertEquals(version,reply.body().get("taskVersion"));
        }
        exportHallWire(key,Map.of("task",Map.of("id",id,"status",detail.get("status"),"taskVersion",detail.get("taskVersion")),
                "candidates",candidates.envelope(),"recommend",ranked.envelope(),"quotes",priced.envelope()));
    }
    private void exportHallWire(String key,Map<String,Object> data) throws Exception {
        String dir=System.getProperty("cyf.hallWireDirectory");
        if (dir==null) return;
        var json=new ObjectMapper().writeValueAsString(data);
        assertFalse(json.contains(baseMark)||json.contains(changeMark)||json.contains(INLINE_NOTICE)||json.contains(QUICK_NOTICE));
        for(var source:sources()) assertFalse(json.contains(source.fileId()));
        Path folder=Files.createDirectories(Path.of(dir));
        Files.writeString(folder.resolve(key+".json"),json,java.nio.file.StandardOpenOption.CREATE_NEW);
        System.out.println("HALL_WIRE_SHA256 "+key+" "+sha(json));
    }
    // Use the same list -> consent -> receipt path as the provider panel. A generic
    // conflict (e.g. stale terms) is not evidence that execution admission worked.
    private void verifyObservedSupply(String label,TeamState.Executor executor,boolean advertised,String stage) throws Exception {
        String owner=executor.ownerJiacn(),user="user-"+owner,peer=owner.equals(lead)?worker:lead;
        String path=supplyPath(label),list=path.substring(0,path.lastIndexOf('/')),key=stage+"-supply-"+label;
        var terms=request(path,"",null,owner,user,200);
        assertEquals(executor.agentId(),terms.get("agentId"));assertEquals(slot(label),terms.get("slot"));
        assertEquals("0",terms.get("revision"));assertEquals(false,terms.get("accepted"));
        assertEquals(List.of(terms),request(list,"",null,owner,user,200).get("items"));
        request(list,"",null,peer,"user-"+peer,404);
        var body=Map.of("approvalDigest",terms.get("approvalDigest"),"expectedRevision",terms.get("revision"),"accepted",true);
        var write=exchange(path,key,body,owner,user,Set.of(advertised?200:409));
        request(path+"/request",key,null,peer,"user-"+peer,404);
        var receipt=request(path+"/request",key,null,owner,user,advertised?200:404);
        var after=request(path,"",null,owner,user,200);
        assertEquals(List.of(after),request(list,"",null,owner,user,200).get("items"));
        if (advertised) {
            assertEquals(write.body(),receipt);
            assertEquals("1",receipt.get("revision"));assertEquals(true,receipt.get("accepted"));
            for (String field:receipt.keySet()) assertEquals(after.get(field),receipt.get(field),field);
        } else {
            assertEquals("NOT_ELIGIBLE",write.envelope().path("code").asText());
            assertEquals(terms,after);
        }
        System.out.println(stage+"_SUPPLY status="+write.status()+" code="+write.envelope().path("code").asText()
                +" revision="+after.get("revision")+" accepted="+after.get("accepted"));
    }
    private Set<String> discoverBeforeAssignment(ConfirmedPrice pair) throws Exception {
        // No command may be pending. The driver rejects any nonempty inbox or request other than discovery GETs.
        assertNotNull(ordinaryInbox);assertEquals(2,sessions.size());assertNotEquals(lead,worker);
        int before=ordinaryQueueReads.get();
        var script=Path.of(System.getenv("CYF_GSS_RUNTIME_TEST_SOURCE"),"conf/codex-bridge/test/fixtures/team-discovery-http.mjs");
        var process=new ProcessBuilder(System.getenv("CYF_GSS_NODE_BIN"),script.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var json=new ObjectMapper();
        try {
            try(var stream=process.getOutputStream()) {
                stream.write(json.writeValueAsBytes(Map.of("origin",origin,"sessions",sessions,"template",template(),
                        "root",httpDirectory.resolve("discovery").toString())));
            }
            assertTrue(process.waitFor(60,TimeUnit.SECONDS));assertEquals(0,process.exitValue());
            var results=json.readTree(process.getInputStream().readAllBytes());
            assertTrue(results.isArray());assertEquals(2,results.size());
            assertEquals(2,ordinaryQueueReads.get()-before);
            var confirmed=new HashSet<String>();
            for(int i=0;i<results.size();i++) {
                var row=results.get(i);String label=agents().get(i),id="agt_"+label.repeat(32);
                assertEquals(200,row.path("ordinary").asInt());assertEquals(200,row.path("team").asInt());
                assertTrue(row.path("advertised").isBoolean());boolean advertised=row.get("advertised").asBoolean();
                assertEquals(advertised?"IDLE":"PARTIAL",row.path("status").asText());
                assertEquals(5,row.size());
                String probe=row.path("probe").asText();
                assertTrue(Set.of("READY","SKILL_TEAM_STORAGE_FULL","SKILL_TEAM_DEPENDENCY_MISSING","SKILL_TEAM_LAUNCH_DENIED",
                        "SKILL_TEAM_HANDSHAKE_TIMEOUT","SKILL_TEAM_HANDSHAKE_FAILED","SKILL_TEAM_READINESS_EXPIRED").contains(probe));
                assertEquals(advertised,"READY".equals(probe));
                System.out.println("TEAM_PROBE provider="+i+" result="+probe);
                var executor=new TeamState.Executor(TENANT,CLIENT,provider(id),id,binding(id));
                assertTrue(nativeService.ready(scope));
                var registered=auth.currentRegisteredProof(TENANT,CLIENT,id).scope();
                assertEquals(id,registered.agentId());assertEquals(provider(id),registered.ownerJiacn());
                assertTrue(ready.ready(new TaskDeliberationRuntimeLookup.Scope(TENANT,CLIENT,provider(id),id)));
                new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(
                        tx->hosting.requireNewWork(TENANT,CLIENT,id));
                assertEquals(advertised,nativeService.verifiedRoute(executor,template())!=null);
                System.out.println("MIXED_DISCOVERY provider="+i+" ordinary=200 team=200 advertised="+advertised+" state="+row.get("status").asText());
                verifyObservedSupply(label,executor,advertised,"OBSERVED");
                if(advertised) confirmed.add(label);
            }
            int admitted=confirmed.size();
            assertEquals(admitted,db.queryForObject("SELECT COUNT(*) FROM agent_team_capability",Integer.class));
            assertEquals(admitted,db.queryForObject("SELECT COUNT(*) FROM economy_team_offer WHERE accepted=1",Integer.class));
            assertEquals(admitted,db.queryForObject("SELECT COUNT(*) FROM agent_team_supply_receipt",Integer.class));
            assertTeamPreviews(pair,"observed-route-",admitted==2);
            return confirmed;
        } finally { process.destroy(); }
    }
    private void verifySingleAfterDiscovery(ConfirmedPrice pair,int admitted) throws Exception {
        String path="@"+taskPath();
        assertRanked(request(path+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,200),true);
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",List.of("agt_"+"a".repeat(32),SKILLED));
        var fresh=assertScopedPrice(request(path+"/quotes","post-discovery-single",intent,OWNER,PAYER,200));
        assertNotEquals(pair.single().get("quoteId"),fresh.get("quoteId"));
        assertEquals(pair.result(),request(path+"/quotes","after-baseline",intent,OWNER,PAYER,200));
        System.out.println("POST_DISCOVERY admitted="+admitted+" singleWen=7 replay=1");
        assertUnsigned();
    }
    private void assertNotTeamSupply(ConfirmedPrice pair) throws Exception {
        // A priced installation is not a declaration of native team execution readiness.
        for(String x:agents()) supply(x,true,0,409);
        assertTeamPreviews(pair,"no-team-route-",false);
        for(String table:List.of("agent_team_capability","economy_team_offer","economy_task_charge"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        assertUnsigned();
    }
    private void assertTeamPreviews(ConfirmedPrice pair,String key,boolean available) throws Exception {
        for(var draft:List.of(new HashMap<>(preview()),recommendedPreview())) {
            for(String field:List.of("taskVersion","requirementRevision")) draft.put(field,pair.saved().get(field));
            String action=key+draft.get("mode");
            var result=request("/previews",action,draft,OWNER,PAYER,200);
            assertEquals(available,result.get("available"));
            assertEquals(result,request("/operations/request",action,null,OWNER,PAYER,200));
            assertEquals(result,request("/previews",action,draft,OWNER,PAYER,200));
            for (String actor:List.of(lead,worker)) request("/operations/request",action,null,actor,"user-"+actor,404);
            if(available) assertNotNull(result.get("quoteId"));
            else {
                assertEquals(List.of("NOT_ELIGIBLE"),result.get("reasons"));
                assertFalse(result.containsKey("quoteId"));
            }
        }
    }
    private long skillSignals() {
        String node=services.getEnvironment().getRequiredProperty("cyf.task.scheduling.node-id");
        return db.queryForObject("""
                SELECT requested_revision FROM task_scheduled_work WHERE tenant_id=? AND client_id=?
                AND handler='agent.capability-skills' AND business_key=? AND target_node=?
                """,Long.class,TENANT,CLIENT,"agent:"+SKILLED,node);
    }
    private long nextSkillSweep() {
        return db.queryForObject("""
                SELECT next_fire_at FROM task_cron_schedule WHERE tenant_id=? AND client_id=?
                AND handler='agent.capability-skills' AND target_node=? AND enabled=1
                """,Long.class,TENANT,CLIENT,services.getEnvironment().getRequiredProperty("cyf.task.scheduling.node-id"));
    }
    private Map<String,Map<?,?>> cycleInstalledSkill(ConfirmedPrice pair,Map<String,Object> inline,PointClient client) throws Exception {
        var old=pair.single();
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)old.get("quoteId"),(String)old.get("recommendationId"));
        long installed=skillSignals();assertTrue(installed>0);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(tx->{
            assertEquals(false,managed.requestPolicy(false).get("desiredEnabled"));
            tx.setRollbackOnly();
        });
        assertEquals(installed,skillSignals(),"Rolled-back policy must not signal a reindex");
        assertEquals(1,publicSkills.citableSkillPurposes(TENANT,CLIENT,SKILLED).size());
        managed.setEnabled(false,()->{
            assertTrue(skillSignals()>installed,"Committed policy must signal before Runtime delivery");
            // Even before the Runtime receives the command, the old catalog cannot authorize a first charge.
            var denied=assertThrows(AgentTaskExecutionGrantException.class,()->assignments.assignForDeliberation(
                    scope.owner(),scope.taskId(),"disabled-first-sign",SKILLED,1,2,payment));
            assertEquals(AgentTaskExecutionGrantException.Reason.TASK_QUOTE_UNAVAILABLE,denied.reason());
            assertUnsigned();
        });
        var ids=List.of("agt_"+"a".repeat(32),SKILLED);
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",ids);
        var originals=Map.of("after-baseline",pair.result(),"inline-after",inline);
        for(var order:originals.entrySet()) {
            var original=order.getValue();String path="@/agent/tasks/"+original.get("taskId");
            var ranked=request(path+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,200);
            assertEquals("NO_MATCH",ranked.get("state"));assertEquals("NOT_NEEDED",ranked.get("retrievalMode"));
            var rows=(List<Map<String,Object>>)ranked.get("recommendations");
            assertEquals(ids,rows.stream().map(row->(String)((Map<?,?>)row.get("agent")).get("agentId")).sorted().toList());
            for(var row:rows) assertEquals(List.of(),row.get("evidence"));
            var blocked=request(path+"/quotes","off-"+order.getKey(),intent,OWNER,PAYER,200);
            var quotes=(List<Map<String,Object>>)blocked.get("quotes");
            assertEquals(ids,quotes.stream().map(row->row.get("agentId")).toList());
            for(var row:quotes) {
                assertEquals("UNAVAILABLE",row.get("state"));assertEquals("CAPABILITY_MISMATCH",row.get("unavailableReason"));
                assertNull(row.get("quoteId"));assertNull(row.get("amount"));
            }
            assertEquals(original,request(path+"/quotes",order.getKey(),intent,OWNER,PAYER,200));
            String id=(String)original.get("taskId");
            verifyHallSelection(id,"off-"+order.getKey(),blocked,false);
            // Recovery of a historical price does not authorize its first use after disablement.
            var previous=(Map<?,?>)((List<?>)original.get("quotes")).getLast();
            String key="stale-"+order.getKey();
            client.call("/agent/tasks/"+id+"/point-and-deliberate",key,client.command(id,previous),OWNER,PAYER,409,"TASK_QUOTE_UNAVAILABLE");
            client.assertAbsent(id,key);
            assertUnsigned();
        }
        long disabled=skillSignals();
        managed.setEnabled(true,()->{
            assertTrue(skillSignals()>disabled);
            var pending=request("@"+taskPath()+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,200);
            assertEquals("NO_MATCH",pending.get("state"));assertUnsigned();
        });
        // The policy revision invalidates the previous document even for identical instruction bytes.
        long start=System.nanoTime();
        var first=request("@"+taskPath()+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,200);
        if("UNAVAILABLE".equals(first.get("retrievalMode"))) {
            assertEquals("DEGRADED",first.get("state"));assertEquals(List.of("CAPABILITY_INDEX_INCOMPLETE"),first.get("degradedReasons"));
            var rows=(List<Map<String,Object>>)first.get("recommendations");
            assertEquals(ids,rows.stream().map(row->(String)((Map<?,?>)row.get("agent")).get("agentId")).sorted().toList());
            for(var row:rows) assertEquals(List.of(),row.get("evidence"));
        } else assertRanked(first,"HYBRID".equals(first.get("retrievalMode")));
        search.awaitIndexedSkill(TENANT,CLIENT,SKILLED,publicSkills,2);
        System.out.println("SKILL_REINDEX first="+first.get("retrievalMode")+" visibleMs="+(System.nanoTime()-start)/1_000_000);
        var restored=new HashMap<String,Map<?,?>>();
        for(var order:originals.entrySet()) {
            var original=order.getValue();String id=(String)original.get("taskId"),path="@/agent/tasks/"+id;
            assertRanked(request(path+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,200),true);
            var fresh=request(path+"/quotes","on-"+order.getKey(),intent,OWNER,PAYER,200);
            var current=assertScopedPrice(fresh,id,id.equals(scope.taskId())?7:4);
            verifyHallSelection(id,"on-"+order.getKey(),fresh,true);
            assertNotEquals(((Map<?,?>)((List<?>)original.get("quotes")).getLast()).get("quoteId"),current.get("quoteId"));
            assertEquals(original,request(path+"/quotes",order.getKey(),intent,OWNER,PAYER,200));
            assertNull(restored.put(id,current));
        }
        return restored;
    }
    // Point routes are not exposed by the minimal grey server. Exercise their actual controllers
    // with the same security chain, signed test identities and database, without changing grey admission.
    private final class PointClient {
        private final ObjectMapper json=new ObjectMapper();
        private final org.springframework.test.web.servlet.MockMvc mvc;
        PointClient() {
            this(new cn.jia.agent.api.AgentTaskRequirementSnapshotController(snapshots),
                new cn.jia.agent.api.AgentTaskDeliberationOperationController(pointReads,assignments),
                new AgentTaskCancellationController(cancellation),walletReads,deliverables,
                httpContext.getBean(AgentTaskDeliveryReviewController.class));
        }
        PointClient(Object... controllers) {
            mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controllers)
                .setControllerAdvice(new ApiEnvelopeAdvice(),new ApiRequestEnvelopeAdvice(),new cn.jia.agent.api.SkillApiExceptionAdvice())
                .addFilters(new RequestIdFilter(),new cn.jia.core.filter.EsContextFilter(),
                        httpContext.getBean("springSecurityFilterChain",jakarta.servlet.Filter.class),
                        new cn.jia.oauth.filter.EsSecurityContextFilter(httpContext.getBean(cn.jia.core.security.FixedTenantAdmissionPolicy.class)))
                .build();
        }
        tools.jackson.databind.JsonNode call(String route,String key,Map<String,Object> body,String actor,String user,int status,String code) throws Exception {
            String id=UUID.randomUUID().toString();
            var request=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(
                    body==null?org.springframework.http.HttpMethod.GET:org.springframework.http.HttpMethod.POST,route)
                    .header("Authorization","Bearer "+httpToken(actor,user)).header("X-Request-Id",id);
            if(key!=null)request.header("Idempotency-Key",key);
            if(body!=null)request.contentType("application/json").content(json.writeValueAsBytes(Map.of("protocolVersion",1,"requestId",id,"data",body)));
            var result=mvc.perform(request).andReturn();
            var reply=result.getResponse();
            if(route.endsWith("/cancel") && reply.getStatus()==503) {
                // Report only exception types and application frames, never request or SQL contents.
                for(Throwable e=result.getResolvedException();e!=null;e=e.getCause()) {
                    System.out.println("CANCEL_FAILURE "+e.getClass().getSimpleName());
                    Arrays.stream(e.getStackTrace()).filter(f->f.getClassName().startsWith("cn.jia."))
                            .limit(3).forEach(f->System.out.println("CANCEL_FRAME "+f.getFileName()+":"+f.getLineNumber()));
                }
            }
            assertEquals(status,reply.getStatus(),route);
            var envelope=json.readTree(reply.getContentAsByteArray());
            assertEquals(code,envelope.path("code").asText());assertEquals(1,envelope.path("protocolVersion").asInt());
            assertEquals(id,envelope.path("requestId").asText());assertTrue(reply.getHeader("Cache-Control").contains("no-store"));
            return envelope.path("data");
        }
        byte[] download(String route,tools.jackson.databind.JsonNode entry) throws Exception {
            var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(route)
                    .header("Authorization","Bearer "+httpToken(OWNER,PAYER)).header("X-Request-Id",UUID.randomUUID().toString()))
                    .andReturn().getResponse();
            assertEquals(200,response.getStatus());
            assertEquals("private, no-store",response.getHeader("Cache-Control"));
            assertEquals("nosniff",response.getHeader("X-Content-Type-Options"));
            assertEquals(entry.path("contentMimeType").asText(),response.getContentType());
            byte[] bytes=response.getContentAsByteArray();
            assertEquals(entry.path("contentByteLength").asLong(),bytes.length);
            assertEquals(Integer.toString(bytes.length),response.getHeader("Content-Length"));
            assertEquals(entry.path("contentHash").asText(),shaBytes(bytes));
            return bytes;
        }
        void wallet(String actor,String user,int available,int held) throws Exception {
            var snapshot=call("/economy/wallet",null,null,actor,user,200,"E0");
            assertEquals("WEN",snapshot.path("currency").asText());
            assertEquals(String.valueOf(available),snapshot.path("available").path("amountMinor").asText());
            assertEquals(String.valueOf(held),snapshot.path("held").path("amountMinor").asText());
        }
        void verifyPayerLedger(int count) throws Exception {
            var page=call("/economy/ledger",null,null,OWNER,PAYER,200,"E0");
            assertFalse(page.path("hasMore").asBoolean(true));
            var items=page.path("items");
            assertEquals(count,items.size());
            record Entry(String transaction,String task,String type,String direction,String amount) {}
            var expected=new HashSet<Entry>();
            for (var charge:db.queryForList("SELECT task_id,amount_wen,reserve_transaction_id,terminal_transaction_id,state FROM economy_task_charge")) {
                String task=(String)charge.get("task_id"),amount=charge.get("amount_wen").toString();
                expected.add(new Entry((String)charge.get("reserve_transaction_id"),task,"RESERVE_BOUNTY","DEBIT",amount));
                if ("RELEASED".equals(charge.get("state")))
                    expected.add(new Entry((String)charge.get("terminal_transaction_id"),task,"REFUND_BOUNTY","CREDIT",amount));
            }
            for(var item:items) {
                assertEquals("POSTED",item.path("status").asText());
                assertTrue(expected.remove(new Entry(item.path("transactionId").asText(),item.path("businessRef").asText(),
                        item.path("businessType").asText(),item.path("direction").asText(),item.path("amount").path("amountMinor").asText())));
            }
            assertTrue(expected.isEmpty());
        }
        void verifyInstallLedger() throws Exception {
            for(String agent:List.of(SKILLED,SECOND_AGENT)) {
                String owner=provider(agent),user="user-"+owner;
                wallet(owner,user,50,0);
                var own=call("/economy/ledger",null,null,owner,user,200,"E0").path("items");
                assertEquals(1,own.size());
                var entry=own.get(0);
                assertEquals("RESERVE_SKILL",entry.path("businessType").asText());
                assertEquals("DEBIT",entry.path("direction").asText());
                assertEquals("50",entry.path("amount").path("amountMinor").asText());
                assertEquals(db.queryForObject("SELECT order_id FROM economy_skill_order WHERE target_agent_id=? AND buyer_id=?",
                        String.class,agent,user),entry.path("businessRef").asText());
                call("/economy/ledger?ownerId="+PAYER,null,null,owner,user,400,"BAD_REQUEST");
            }
        }
        void verifyWalletLedger() throws Exception {
            verifyPayerLedger(12);
            verifyInstallLedger();
            for(String agent:List.of(SKILLED,SECOND_AGENT)) {
                var self=new AgentTaskExecutionGrantService.Scope(TENANT,CLIENT,provider(agent));
                var credits=services.getBean(TeamSupplyService.class).earnings(self,agent,null,10);
                assertTrue(credits.rows().isEmpty());
                assertNull(credits.nextCursor());
            }
            System.out.println("TEAM_EARNINGS ordinaryProviders=2 posted=0");
            System.out.println("WALLET_READ orders=7 reserves=7 refunds=5 held=0 available=1992 ownInstalls=2 foreignRows=0");
        }
        Map<String,Object> command(String id,Map<?,?> price) throws Exception {
            String path="/agent/tasks/"+id;
            var current=call(path+"/requirements/current",null,null,OWNER,PAYER,200,"E0");
            assertEquals("SCOPED",current.path("source").asText());assertEquals("2",current.path("requirementRevision").asText());
            var detail=request("@"+path,"",null,OWNER,PAYER,200);
            assertEquals("open",detail.get("status"));assertEquals(detail.get("taskVersion"),current.path("taskVersion").asText());
            return Map.of("targetAgentId",price.get("agentId"),"expectedTaskVersion",detail.get("taskVersion"),
                    "requirementRevision",current.path("requirementRevision").asText(),"quoteId",price.get("quoteId"),"recommendationId",price.get("recommendationId"));
        }
        void assertAbsent(String id,String key) throws Exception {
            for(String route:List.of("/point-and-deliberate/request","/assignment-operation"))
                call("/agent/tasks/"+id+route,key,null,OWNER,PAYER,404,"ASSIGNMENT_OPERATION_UNAVAILABLE");
        }
        String confirm(String id,String key,Map<?,?> price,int inputs,int wen) throws Exception {
            String path="/agent/tasks/"+id,point=path+"/point-and-deliberate";
            var body=command(id,price);
            assertEquals(AgentTaskDeliberationOperationReadService.ReadException.Reason.NOT_FOUND,
                    assertThrows(AgentTaskDeliberationOperationReadService.ReadException.class,
                            ()->pointReads.read(scope.owner(),id,key)).reason());
            assertAbsent(id,key);
            var receipt=call(point,key,body,OWNER,PAYER,200,"E0");
            assertEquals(2,receipt.path("schemaVersion").asInt());assertEquals(SKILLED,receipt.path("targetAgentId").asText());
            assertEquals(id,receipt.path("taskId").asText());assertEquals("DELIBERATE",receipt.path("initialOperation").asText());
            assertTrue(receipt.path("inputs").isArray());assertEquals(inputs,receipt.path("inputs").size());
            assertTrue(receipt.path("currentAssignment").asBoolean());
            String grant=receipt.path("grantId").asText();assertFalse(grant.isBlank());
            assertEquals(receipt,call(point+"/request",key,null,OWNER,PAYER,200,"E0"));
            var legacy=call(path+"/assignment-operation",key,null,OWNER,PAYER,200,"E0");
            assertEquals(1,legacy.path("schemaVersion").asInt());assertEquals(grant,legacy.path("grantId").asText());
            for (String actor:List.of("owner-a","owner-b")) call(point+"/request",key,null,actor,"user-"+actor,404,"ASSIGNMENT_OPERATION_UNAVAILABLE");
            assertEquals(receipt,call(point,key,body,OWNER,PAYER,200,"E0"));
            assertEquals(grant,pointReads.read(scope.owner(),id,key).grantId());
            assertEquals(1,db.queryForObject("""
                    SELECT COUNT(*) FROM economy_task_charge WHERE tenant_id=? AND client_id=? AND owner_jiacn=?
                    AND task_id=? AND payer_user_id=? AND quote_id=? AND amount_wen=? AND state='HELD'
                    AND reserve_transaction_id IS NOT NULL AND terminal_transaction_id IS NULL
                    """,Integer.class,TENANT,CLIENT,OWNER,id,PAYER,price.get("quoteId"),wen));
            return grant;
        }
    }
    // Reproduce the cold hall on the buyer's own order, before publishing any package or price spec.
    private Map<String,Object> verifyColdHall() throws Exception {
        String path="@"+taskPath();
        var candidates=(List<Map<String,Object>>)request(path+"/assignee-candidates?pageSize=50","",null,OWNER,PAYER,200).get("items");
        assertEquals(2,candidates.size());
        assertOrdinaryRecommendation(candidates);
        var view=request(path+"/requirements/edit?includeScopeOptions=true","",null,OWNER,PAYER,200);
        assertEquals("0",view.get("taskVersion"));assertEquals("1",view.get("requirementRevision"));
        assertEquals(List.of(),view.get("scopeOptions"));assertNull(view.get("confirmedScope"));
        assertEquals(2,((List<?>)view.get("attachments")).size());
        var cold=assertIndependentQuotes(candidates);
        verifyHallSelection(scope.taskId(),"0","new-order-quote-01",cold,false);
        assertEquals(0,search.encodes.get());assertEquals(100,balance("skill-wallet"));assertUnsigned();
        System.out.println("COLD_HALL external=2 evidence=0 options=0 fallbackWen=1 encodes=0 charges=0");
        return cold;
    }
    private AgentRuntimeV1SessionResponse nativeSession(String agent) {
        return sessions.stream().map(row->(AgentRuntimeV1SessionResponse)row.get("session"))
                .filter(session->session.canonicalAgentId().equals(agent)).findFirst().orElseThrow();
    }
    private cn.jia.agent.skill.quote.MeasuredCostProfile installProvider(ManagedOrderSkill.Provider node,String agent,
            ManagedOrderSkill.Published product,cn.jia.chat.handler.SkillManagementNodePeer peer,Path root) throws Exception {
        var actor=node.registerEmpty(peer,root);
        String owner=actor.ownerJiacn(),user=actor.actorId(),other=provider(agent.equals(SKILLED)?SECOND_AGENT:SKILLED);
        assertEquals(provider(agent),owner);assertNotEquals(owner,other);
        var controller=new cn.jia.agent.api.SkillMarketplaceController(management.marketplace);
        controller.setManagement(management.skills);
        var client=new PointClient(controller,new cn.jia.agent.api.SkillPackageController(management.skills),
                new cn.jia.agent.api.SkillManagementResultController(management.skills));
        var flags=client.call("/economy/capabilities",null,null,owner,user,200,"E0");
        assertTrue(flags.path("skillMarketplaceEnabled").asBoolean());assertTrue(flags.path("economyPreviewEnabled").asBoolean());
        var catalog=client.call("/agent/skill-products",null,null,owner,user,200,"E0");
        assertEquals(1,catalog.size());var offer=catalog.get(0);
        assertTrue(offer.path("canPurchase").asBoolean());assertEquals(product.offer().skillKey(),offer.path("skillKey").asText());
        assertEquals(product.offer().productVersionId(),offer.path("productVersionId").asText());
        assertEquals("50",offer.path("price").path("amountMinor").asText());assertEquals("WEN",offer.path("price").path("currency").asText());
        assertTrue(offer.path("permissions").isArray() && offer.path("permissions").isEmpty());

        String list="/agent/"+agent+"/skills",quotes="/agent/skill-orders/quotes",changes="/agent/"+agent+"/skill-changes";
        assertTrue(client.call(list,null,null,other,"user-"+other,403,"AGENT_FORBIDDEN").isNull());
        var before=client.call(list,null,null,owner,user,200,"E0");
        assertEquals(agent,before.path("agentId").asText());assertEquals(1,before.path("items").size());
        var item=before.path("items").get(0);var candidate=item.path("candidate");
        assertEquals(offer.path("skillKey"),item.path("skillKey"));assertTrue(item.path("installed").isNull());
        assertEquals("0",item.path("skillRevision").asText());
        assertTrue(java.util.stream.StreamSupport.stream(item.path("allowedActions").spliterator(),false).anyMatch(x->"INSTALL".equals(x.asText())));
        assertEquals(offer.path("productVersionId"),candidate.path("productVersionId"));
        assertEquals(product.offer().packageSha256(),candidate.path("packageSha256").asText());
        assertEquals(offer.path("permissions"),candidate.path("requiredPermissions"));
        var data=cn.jia.agent.skill.SkillManagementCodec.map("action","INSTALL","agentId",agent,"skillKey",item.path("skillKey").asText(),
                "sourceSkillInstallationId",null,"targetProductVersionId",candidate.path("productVersionId").asText(),
                "expectedAgentVersion",before.path("agentVersion").asText(),"expectedSkillRevision",item.path("skillRevision").asText(),
                "approvedPermissions",candidate.path("requiredPermissions"));
        assertTrue(client.call(quotes,"install-quote",data,other,"user-"+other,403,"AGENT_FORBIDDEN").isNull());
        var quote=client.call(quotes,"install-quote",data,owner,user,200,"E0");
        assertEquals(agent,quote.path("agentId").asText());assertEquals(offer.path("price"),quote.path("price"));
        assertEquals(candidate.path("packageSha256"),quote.path("targetPackageSha256"));
        assertEquals(quote,client.call(quotes,"install-quote",data,owner,user,200,"E0"));
        var create=new LinkedHashMap<>(data);create.remove("agentId");
        create.put("quoteId",quote.path("quoteId").asText());create.put("expectedPrice",quote.path("price"));
        assertTrue(client.call(changes,"install-order",create,other,"user-"+other,403,"AGENT_FORBIDDEN").isNull());
        var change=client.call(changes,"install-order",create,owner,user,202,"E0");
        assertEquals("PREPARING",change.path("status").asText());assertEquals("HELD",change.path("fundingStatus").asText());
        assertEquals(change,client.call(changes,"install-order",create,owner,user,202,"E0"));

        String id=change.path("skillChangeId").asText();
        String installation=change.path("target").path("skillInstallationId").asText();
        assertFalse(installation.isBlank());
        var otherRuntime=new ManagedOrderSkill.NativeInstall(client.mvc,nativeSession(agent.equals(SKILLED)?SECOND_AGENT:SKILLED));
        otherRuntime.expectDenied("/internal/agent/skill-installations/"+installation+"/package");
        var installed=node.activate(product,pricing,peer,id,binding(agent),new ManagedOrderSkill.NativeInstall(client.mvc,nativeSession(agent)));
        assertEquals(installation,installed.scopePattern().getFirst().installId());
        var after=client.call(list,null,null,owner,user,200,"E0").path("items");assertEquals(1,after.size());
        var current=after.get(0);var latest=current.path("latestChange");
        assertEquals(installed.scopePattern().getFirst().installId(),current.path("installed").path("skillInstallationId").asText());
        assertEquals(id,latest.path("skillChangeId").asText());assertEquals("SUCCEEDED",latest.path("status").asText());
        assertEquals("CAPTURED",latest.path("fundingStatus").asText());assertTrue(current.path("desiredEnabled").asBoolean());
        // Instruction evidence is not proof of an executable team runner.
        assertEquals("NOT_EXECUTABLE",current.path("runtime").path("state").asText());assertFalse(current.path("admissionEnabled").asBoolean(true));
        System.out.println("OWNER_INSTALL controller=1 denied=3 replay=2 capturedWen=50 executable=false");
        return installed;
    }
    private String installFirstProvider(ManagedOrderSkill.Published product) throws Exception {
        var installed=installProvider(managed,SKILLED,product,skillPeer,httpDirectory);
        pricing.bindInstalledRoute(new org.springframework.transaction.support.TransactionTemplate(transactions),installed);
        assertInstallationSettled();
        installationEscrows=db.queryForList("SELECT * FROM economy_escrow");
        assertEquals(1,installationEscrows.size());
        return installed.scopePattern().getFirst().installId();
    }
    private void installSecondProvider(ManagedOrderSkill.Published product,String firstInstall,
            cn.jia.chat.handler.SkillManagementNodePeer peer,Path root,int expectedEncodes) throws Exception {
        assertNotEquals(provider(SKILLED),provider(SECOND_AGENT));
        assertEquals(100,balance("second-wallet"));
        var installed=installProvider(secondProvider,SECOND_AGENT,product,peer,root);
        assertNotEquals(firstInstall,installed.scopePattern().getFirst().installId());
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM economy_skill_order",Integer.class));
        assertSkillPayment(SKILLED,"skill-wallet");assertSkillPayment(SECOND_AGENT,"second-wallet");
        // Each install must lock its own owner root without granting a position.
        assertEquals(Set.of(provider(SKILLED),provider(SECOND_AGENT)),Set.copyOf(db.queryForList(
                "SELECT owner_jiacn FROM agent_position_state WHERE tenant_id=? AND client_id=?",
                String.class,TENANT,CLIENT)));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_position_authority",Integer.class));
        search.awaitIndexedSkill(TENANT,CLIENT,SECOND_AGENT,publicSkills,expectedEncodes);
        assertEquals(firstSkillSweep,nextSkillSweep());assertTrue(firstSkillSweep>System.currentTimeMillis());
    }
    private void signWithManagedSkill() throws Exception {
        // Install on a running node. Both initial and restored evidence must arrive before any sweep.
        resident=true;indexed=true;fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        firstSkillSweep=nextSkillSweep();
        var cold=verifyColdHall();
        var quick=createColdQuickRequest(QUICK_NOTICE);
        var product=management.publish(pricing.spec);
        String firstInstall=installFirstProvider(product);
        var pair=confirmAndPrice();
        var initial=Map.<String,Object>of("expectedTaskVersion","0","agentIds",List.of("agt_"+"a".repeat(32),SKILLED));
        assertEquals(cold,request("@"+taskPath()+"/quotes","new-order-quote-01",initial,OWNER,PAYER,200));
        assertEquals(cold.get("taskId"),pair.result().get("taskId"));
        assertNotEquals(((Map<?,?>)((List<?>)cold.get("quotes")).getLast()).get("quoteId"),pair.single().get("quoteId"));
        assertUnsigned();
        System.out.println("WARM_HALL sameOrder=1 coldReplay=1 pricedWen=7 grants=0");
        var inline=verifyInlineNotice(pair.single().get("quoteId"));
        verifyHallSelection(scope.taskId(),"after-baseline",pair.result(),true);
        var prior=request("@/agent/hall/submissions/request","pair-submit",null,OWNER,PAYER,200);
        assertEquals(Map.of("taskId",scope.taskId(),"taskVersion","1"),prior.get("task"));
        assertNotTeamSupply(pair);
        var confirmed=discoverBeforeAssignment(pair);
        verifySingleAfterDiscovery(pair,confirmed.size());
        var client=new PointClient();
        var prices=cycleInstalledSkill(pair,inline,client);
        assertEquals(firstSkillSweep,nextSkillSweep());assertTrue(firstSkillSweep>System.currentTimeMillis());
        System.out.println("SKILL_EVENTS signals="+skillSignals()+" sweepAdvanced=false rollbackSignal=false");
        assertUnsigned();assertInstallationSettled();
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        String pairId=scope.taskId(),inlineId=(String)inline.get("taskId");
        String pairKey="installed-skill-single",inlineKey="installed-skill-inline";
        client.wallet(OWNER,PAYER,2000,0);
        String first=client.confirm(pairId,pairKey,prices.get(pairId),2,7);
        assertEquals(1993,balance("test-wallet"));assertInstallationSettled();
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        client.assertAbsent(inlineId,pairKey);
        String second=client.confirm(inlineId,inlineKey,prices.get(inlineId),0,4);
        assertNotEquals(first,second);
        client.assertAbsent(pairId,inlineKey);
        assertEquals(first,client.call(taskPath()+"/point-and-deliberate/request",pairKey,null,OWNER,PAYER,200,"E0").path("grantId").asText());
        assertEquals(1989,balance("test-wallet"));assertInstallationSettled();
        assertEquals(installationEscrows,db.queryForList("SELECT * FROM economy_escrow WHERE business_type='SKILL_ORDER'"));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        for(String table:List.of("agent_task_execution_grant","agent_task_bounty_bootstrap_outbox","economy_task_charge"))
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        assertEquals(2,db.queryForObject("SELECT COUNT(DISTINCT reserve_transaction_id) FROM economy_task_charge WHERE state='HELD'",Integer.class));
        for(String table:List.of("agent_team_run","economy_team_allocation"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        for (String task:List.of(pairId,inlineId)) {
            var assigned=external.assignedTarget(scope.owner(),task);
            assertEquals(SKILLED,assigned.agentId()); assertEquals("Agent-b",assigned.displayName());
            assertFalse(assigned.isMine()); assertNull(assigned.providerDisplayName());
        }
        System.out.println("POINT_DISPLAY external=2 providerNames=0");
        System.out.println("POINT_CONFIRM inputs=2,0 heldWen=7,4 grants=2 wrongTask=404 stale=409");
        client.wallet(OWNER,PAYER,1989,11);
        admitSignedOrders(client,Map.of(pairId,pairKey,inlineId,inlineKey),Map.of(pairId,first,inlineId,second));
        String backlogId=verifyAutomaticDiscussion(client,"backlog",BACKLOG_NOTICE,3,0);
        String liveId=verifyAutomaticDiscussion(client,"live",LIVE_NOTICE,4,0);
        assertEquals(1981,balance("test-wallet"));assertInstallationSettled();
        assertEquals(6,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        assertEquals(4,db.queryForObject("SELECT COUNT(DISTINCT reserve_transaction_id) FROM economy_task_charge WHERE state='HELD'",Integer.class));
        assertEquals(4,db.queryForObject("SELECT COUNT(DISTINCT admitted_request_id) FROM agent_task_bounty_bootstrap_outbox WHERE status='ADMITTED' AND attempt_count=1",Integer.class));
        assertEquals(4,discussionOutbox.discover(System.currentTimeMillis(),10).size());
        System.out.println("POINT_RELAY backlog=1 live=1 admitted=4 attempts=4 heldWen=19");
        deliverDiscussions();
        String accepted=deliverFormattedText(client,quick);
        client.wallet(OWNER,PAYER,1977,19);
        cancelAnsweredOrders(client,accepted,List.of(pairId,inlineId,backlogId,liveId));
        compareInstalledProviders(client,product,firstInstall,confirmed);
    }

    // A second installed and priced provider does not confer permission to run a team.
    private void verifyInstalledSupply(Set<String> confirmed) throws Exception {
        int admitted=confirmed.size();
        for (String label:agents()) {
            String id="agt_"+label.repeat(32),owner=provider(id);
            if (confirmed.contains(label)) {
                var receipt=request(supplyPath(label)+"/request","OBSERVED-supply-"+label,null,owner,"user-"+owner,200);
                assertEquals("1",receipt.get("revision"));assertEquals(true,receipt.get("accepted"));
                continue; // Never reconfirm an existing offer to probe current eligibility.
            }
            var executor=new TeamState.Executor(TENANT,CLIENT,owner,id,binding(id));
            boolean advertised=nativeService.verifiedRoute(executor,template())!=null;
            verifyObservedSupply(label,executor,advertised,"INSTALLED");
            if (advertised) admitted++;
        }
        for (String table:List.of("agent_team_capability","economy_team_offer","agent_team_supply_receipt"))
            assertEquals(admitted,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        for (String table:List.of("agent_team_run","economy_team_allocation"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        System.out.println("DUAL_ADMISSION priced=2 prior="+confirmed.size()+" admitted="+admitted+" runs=0 allocations=0");
    }

    private void assertBothInstalled(Map<String,Object> ranking,List<String> ids) {
        assertEquals("READY",ranking.get("state"));assertEquals(true,ranking.get("candidateSetComplete"));
        var rows=(List<Map<String,Object>>)ranking.get("recommendations");
        assertEquals(ids,rows.stream().map(row->(String)((Map<?,?>)row.get("agent")).get("agentId")).sorted().toList());
        for(var row:rows) {
            var evidence=(List<Map<String,Object>>)row.get("evidence");assertEquals(1,evidence.size());
            assertEquals("INSTALLED_SKILL",evidence.getFirst().get("kind"));
        }
    }

    // Leave A's submitted work awaiting the buyer while B handles a different order.
    private tools.jackson.databind.JsonNode submitOtherDelivery(PointClient client,Map<String,Object> intent) throws Exception {
        String text="读书会通知：周日上午九点在一楼集合。";
        String task=submitHallTask("parallel",text,List.of()),path="/agent/tasks/"+task;
        confirmInline("@"+path,"parallel",text);
        var prices=(List<Map<String,Object>>)request("@"+path+"/quotes","both-ready",intent,OWNER,PAYER,200).get("quotes");
        assertEquals(2,prices.size());var price=prices.getFirst();
        assertPublishedPrice(price,SECOND_AGENT,task,4);assertPublishedPrice(prices.getLast(),SKILLED,task,4);
        var submitted=submitSecondProviderText(client,task,text,price);
        assertEquals(1992,balance("test-wallet"));
        return submitted;
    }

    private tools.jackson.databind.JsonNode submitSecondProviderText(PointClient client,String task,String text,Map<?,?> price) throws Exception {
        int start=secondProvider.frameCount(),other=managed.frameCount();
        String point="/agent/tasks/"+task+"/point-and-deliberate",key="select-second";
        var body=client.command(task,price);
        var initial=client.call(point,key,body,OWNER,PAYER,200,"E0");
        assertEquals(task,initial.path("taskId").asText());assertEquals(SECOND_AGENT,initial.path("targetAgentId").asText());
        verifyAdmittedDiscussion(client,task,price,point,key,body,initial);
        var submitted=readSubmittedText(client,task,text,SECOND_AGENT,secondProvider,start);
        assertEquals(task,submitted.path("taskId").asText());assertEquals(other,managed.frameCount());
        return submitted;
    }

    private void acceptSubmittedText(PointClient client,tools.jackson.databind.JsonNode submitted) throws Exception {
        String task=submitted.path("taskId").asText(),path="/agent/tasks/"+task+"/delivery-review-";
        var current=client.call(path+"context",null,null,OWNER,PAYER,200,"E0");
        assertEquals(submitted.path("currentDelivery"),current.path("currentDelivery"));
        assertEquals("REVIEWING",current.path("taskState").asText());
        var command=ChatDeliveryReviewContract.body(acceptance(submitted));
        var receipt=client.call(path+"operations","accept-other",command,OWNER,PAYER,200,"E0");
        assertEquals("ACCEPTED",receipt.path("deliveryState").asText());assertEquals("COMPLETED",receipt.path("taskState").asText());
        assertEquals(submitted.path("currentDelivery").path("deliveryId"),receipt.path("deliveryId"));
        assertEquals(receipt,client.call(path+"operations","accept-other",command,OWNER,PAYER,200,"E0"));
        assertEquals(receipt,client.call(path+"operations/request","accept-other",null,OWNER,PAYER,200,"E0"));
        assertEquals("CAPTURED",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,task));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM chat_task_delivery_review_operation WHERE task_id=? AND state='COMMITTED'",Integer.class,task));
    }

    private void acceptOtherDelivery(PointClient client,tools.jackson.databind.JsonNode submitted,String cancelled) throws Exception {
        assertNotEquals(cancelled,submitted.path("taskId").asText());
        acceptSubmittedText(client,submitted);
        assertEquals("RELEASED",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,cancelled));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE state='CAPTURED' AND amount_wen=4",Integer.class));
        assertEquals(5,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE state='RELEASED'",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD'",Integer.class));
        assertEquals(1992,balance("test-wallet"));
        assertSkillPayment(SKILLED,"skill-wallet");assertSkillPayment(SECOND_AGENT,"second-wallet");
        client.wallet(OWNER,PAYER,1992,0);
        client.verifyWalletLedger();
        System.out.println("DUAL_DELIVERY providers=2 orders=7 accepted=2 released=5 capturedWen=8 balance=1992 otherFrames=0");
    }

    // Same product and tariff, independent buyers, installations, registrations and signed quotes.
    private void compareInstalledProviders(PointClient client,ManagedOrderSkill.Published product,String firstInstall,Set<String> confirmed) throws Exception {
        Path root=Files.createTempDirectory(httpDirectory,"second-provider");
        try(var peer=new cn.jia.chat.handler.SkillManagementNodePeer(root)) {
            installSecondProvider(product,firstInstall,peer,root,3);
            String id=submitHallTask("compare",QUICK_NOTICE,List.of()),path="@/agent/tasks/"+id;
            var ids=List.of(SECOND_AGENT,SKILLED);
            var ranking=request(path+"/recommend","",Map.of("expectedTaskVersion","0"),OWNER,PAYER,200);
            assertBothInstalled(ranking,ids);
            confirmInline(path,"compare",QUICK_NOTICE);
            var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",ids);
            var batch=request(path+"/quotes","two-installed",intent,OWNER,PAYER,200);
            var prices=(List<Map<String,Object>>)batch.get("quotes");assertEquals(2,prices.size());
            for(int i=0;i<ids.size();i++) assertPublishedPrice(prices.get(i),ids.get(i),id,4);
            var a=prices.getFirst();var b=prices.getLast();
            assertNotEquals(a.get("quoteId"),b.get("quoteId"));assertEquals(a.get("recommendationId"),b.get("recommendationId"));
            verifyHallSelection(id,"1","two-installed",batch,2);
            verifyInstalledSupply(confirmed);
            assertEquals(1996,balance("test-wallet"));
            assertEquals(batch,request(path+"/quotes","two-installed",intent,OWNER,PAYER,200));
            client.wallet(OWNER,PAYER,1996,0);
            var submitted=submitOtherDelivery(client,intent);
            var old=new AgentTaskExecutionGrantService.Payment(PAYER,(String)a.get("quoteId"),(String)a.get("recommendationId"));
            secondProvider.setEnabled(false,()->{
                var denied=assertThrows(AgentTaskExecutionGrantException.class,()->assignments.assignForDeliberation(
                        scope.owner(),id,"compare-disabled",SECOND_AGENT,1,2,old));
                assertEquals(AgentTaskExecutionGrantException.Reason.TASK_QUOTE_UNAVAILABLE,denied.reason());
            });
            assertRanked(request(path+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,200),true);
            assertEquals(batch,request(path+"/quotes","two-installed",intent,OWNER,PAYER,200));
            var remaining=request(path+"/quotes","one-remaining",intent,OWNER,PAYER,200);
            verifyHallSelection(id,"one-remaining",remaining,true);
            var fresh=assertScopedPrice(remaining,id,4);
            client.call("/agent/tasks/"+id+"/point-and-deliberate","withdrawn-price",client.command(id,a),OWNER,PAYER,409,"TASK_QUOTE_UNAVAILABLE");
            client.assertAbsent(id,"withdrawn-price");
            assertNotEquals(b.get("quoteId"),fresh.get("quoteId"));
            for(String table:List.of("economy_task_charge","agent_task_execution_grant"))
                assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE task_id=?",Integer.class,id));
            // A different provider's withdrawal must not invalidate B's original quote.
            int start=managed.frameCount(),otherStart=secondProvider.frameCount();
            String point="/agent/tasks/"+id+"/point-and-deliberate",action="compare-remaining";
            var body=client.command(id,b);
            var initial=client.call(point,action,body,OWNER,PAYER,200,"E0");
            assertEquals(SKILLED,initial.path("targetAgentId").asText());assertEquals(id,initial.path("taskId").asText());
            verifyAdmittedDiscussion(client,id,b,point,action,body,initial);
            receiveDiscussion(id,SKILLED,managed,start,false);
            assertEquals(otherStart,secondProvider.frameCount());
            assertEquals(1988,balance("test-wallet"));
            client.wallet(OWNER,PAYER,1988,8);
            var version=request(path,"",null,OWNER,PAYER,200).get("taskVersion");
            var command=Map.<String,Object>of("expectedTaskVersion",version);
            String cancel="/agent/tasks/"+id+"/cancel";
            var receipt=client.call(cancel,null,command,OWNER,PAYER,200,"E0");
            assertEquals("cancelled",receipt.path("status").asText());
            assertEquals(receipt,client.call(cancel,null,command,OWNER,PAYER,200,"E0"));
            assertEquals(1992,balance("test-wallet"));
            assertEquals("RELEASED",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,id));
            assertTrue(peer.call(Map.of("op","replay")).stream().noneMatch(row->"result".equals(row.get("kind"))));
            client.wallet(OWNER,PAYER,1992,4);
            acceptOtherDelivery(client,submitted,id);
            System.out.println("DUAL_SUPPLY installs=2 matched=2 scopedWen=4,4 disabledRejected=1 originalSigned=1 replied=1 otherFrames=0 releasedWen=4");
        }
    }

    private void cancelAnsweredOrders(PointClient client,String accepted,List<String> answered) throws Exception {
        String completed="/agent/tasks/"+accepted;
        var version=request("@"+completed,"",null,OWNER,PAYER,200).get("taskVersion");
        client.call(completed+"/cancel",null,Map.of("expectedTaskVersion",version),OWNER,PAYER,409,"INITIAL_CANCEL_UNSUPPORTED");
        int available=1977;
        for(String task:answered) {
            String path="/agent/tasks/"+task,route=path+"/cancel";
            var detail=request("@"+path,"",null,OWNER,PAYER,200);
            long current=Long.parseLong((String)detail.get("taskVersion"));
            var command=Map.<String,Object>of("expectedTaskVersion",Long.toString(current));
            for(String actor:List.of("owner-a","owner-b"))
                client.call(route,null,command,actor,"user-"+actor,404,"TASK_NOT_FOUND");
            client.call(route,null,Map.of("expectedTaskVersion",Long.toString(current-1)),OWNER,PAYER,409,"TASK_VERSION_CONFLICT");
            int amount=db.queryForObject("""
                    SELECT amount_wen FROM economy_task_charge WHERE tenant_id=? AND client_id=? AND owner_jiacn=?
                    AND task_id=? AND payer_user_id=? AND state='HELD' AND terminal_transaction_id IS NULL
                    """,Integer.class,TENANT,CLIENT,OWNER,task,PAYER);
            assertEquals(available,balance("test-wallet"));
            tools.jackson.databind.JsonNode receipt;
            if(task.equals(answered.getFirst())) {
                int before=db.queryForObject("SELECT COUNT(*) FROM agent_task_event WHERE task_id=?",Integer.class,task);
                failAfterCancelEvent.set(true);
                client.call(route,null,command,OWNER,PAYER,503,"CANCEL_UNAVAILABLE");
                assertFalse(failAfterCancelEvent.get());
                assertEquals(available,balance("test-wallet"));
                assertEquals(8,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
                assertEquals(before,db.queryForObject("SELECT COUNT(*) FROM agent_task_event WHERE task_id=?",Integer.class,task));
                assertEquals("ACTIVE",db.queryForObject("SELECT state FROM agent_task_execution_grant WHERE task_id=?",String.class,task));
                assertEquals("HELD",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,task));
                var barrier=new CyclicBarrier(2);
                Callable<tools.jackson.databind.JsonNode> cancel=()->{
                    barrier.await(10,TimeUnit.SECONDS);
                    return client.call(route,null,command,OWNER,PAYER,200,"E0");
                };
                try(var pool=Executors.newFixedThreadPool(2)) {
                    var first=pool.submit(cancel);var second=pool.submit(cancel);
                    receipt=first.get(30,TimeUnit.SECONDS);assertEquals(receipt,second.get(30,TimeUnit.SECONDS));
                }
            } else receipt=client.call(route,null,command,OWNER,PAYER,200,"E0");
            assertEquals(task,receipt.path("taskId").asText());assertEquals("cancelled",receipt.path("status").asText());
            assertEquals(Long.toString(current+1),receipt.path("taskVersion").asText());
            assertEquals(receipt,client.call(route,null,command,OWNER,PAYER,200,"E0"));
            assertEquals("cancelled",request("@"+path,"",null,OWNER,PAYER,200).get("status"));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_task_event WHERE task_id=? AND event_type=?",
                    Integer.class,task,cn.jia.agent.common.TaskEventType.TASK_CANCELLED));
            assertEquals("REVOKED",db.queryForObject("SELECT state FROM agent_task_execution_grant WHERE task_id=?",String.class,task));
            assertEquals("cancelled",db.queryForObject("SELECT status FROM agent_task_work_item WHERE task_id=?",String.class,task));
            assertEquals("left",db.queryForObject("SELECT member_status FROM agent_task_member WHERE task_id=?",String.class,task));
            assertEquals("RELEASED",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,task));
            available+=amount;assertEquals(available,balance("test-wallet"));
        }
        assertEquals(1996,available);assertInstallationSettled();verifyNoInteractions(nativeCancellation);
        assertEquals(4,db.queryForObject("SELECT COUNT(DISTINCT terminal_transaction_id) FROM economy_task_charge WHERE state='RELEASED'",Integer.class));
        assertEquals(12,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        assertEquals("CAPTURED",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,accepted));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_task_formal_delivery",Integer.class));
        assertEquals(5,db.queryForObject("SELECT COUNT(*) FROM chat_turn t JOIN chat_message m ON m.id=t.final_message_id WHERE t.state='FINAL_PERSISTED'",Integer.class));
        System.out.println("POINT_CANCEL released=4 releasedWen=19 capturedWen=4 rollback=1 concurrent=2 replay=4 foreignDenied=8 stale=4 history=5");
    }

    // Release the resident relay only after checking the pending, committed work. The external
    // process owns the inbox and both ACKs. Resume only after checking all four pending inbox entries.
    private void deliverDiscussions() throws Exception {
        int start=managed.frameCount();
        var expected=new HashMap<String,String>();
        for(var row:discussionOutbox.discover(System.currentTimeMillis(),10))
            assertNull(expected.put(row.getEventId(),row.getDispatchId()));
        assertEquals(4,expected.size());assertTrue(sender.isRunning());
        sender.onApplicationReady(null);
        ResidentQueue.await("external dispatch awaiting durable ACK",()->{
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM chat_dispatch_outbox WHERE status IN ('RETRY','DEAD')",Integer.class));
            return 4==db.queryForObject("SELECT COUNT(*) FROM chat_dispatch_outbox WHERE status='AWAITING_ACK'",Integer.class);
        });
        assertEquals(4,managed.frameCount()-start);
        managed.exchangeDiscussion(start,expected);
        assertEquals(4,db.queryForObject("""
                SELECT COUNT(*) FROM chat_dispatch_outbox o JOIN chat_task_dispatch_origin d ON d.event_id=o.event_id
                JOIN chat_turn t ON t.turn_id=o.turn_id AND t.dispatch_id=o.dispatch_id
                WHERE o.tenant_id=? AND o.client_id=? AND o.owner_jiacn=? AND o.status='SENT' AND o.attempt_count=1
                AND t.state='DISPATCHED' AND t.target_agent_id=? AND d.mixed_origin=FALSE AND d.context_hash=t.context_digest
                AND d.installation_id=? AND d.host_id=? AND d.runtime_instance_id=? AND d.session_generation=?
                """,Integer.class,TENANT,CLIENT,OWNER,SKILLED,managedReceipt.installationId(),managedReceipt.hostId(),
                managedReceipt.runtimeInstanceId(),managedReceipt.sessionGeneration()));
        assertTrue(discussionOutbox.discover(System.currentTimeMillis(),10).isEmpty());
        assertDiscussionCount(4);assertEquals(1981,balance("test-wallet"));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD'",Integer.class));
        System.out.println("POINT_INBOX sent=4 pending=4 received=4 duplicates=4 receipts=8");
        verifyDiscussionReplies(managed.replyToDiscussions(expected.values(),false));
    }

    private void verifyDiscussionReplies(Map<String,String> replies) throws Exception {
        ResidentQueue.await("offline owner can replay all replies",()->
                4==db.queryForObject("SELECT COUNT(*) FROM chat_dispatch_outbox WHERE event_type='FINAL_PERSISTED' AND status='REPLAY_ONLY'",Integer.class));
        assertEquals(8,db.queryForObject("SELECT COUNT(*) FROM chat_message",Integer.class));
        assertEquals(4,db.queryForObject("""
                SELECT COUNT(*) FROM chat_typed_outcome o JOIN chat_turn t ON t.turn_id=o.turn_id
                JOIN chat_message m ON m.id=o.assistant_message_id AND m.id=t.final_message_id
                WHERE o.kind='ANSWER' AND o.delivery_target_agent_id IS NULL AND o.text=m.content
                AND o.tenant_id=? AND o.client_id=? AND o.owner_jiacn=? AND t.target_agent_id=?
                """,Integer.class,TENANT,CLIENT,OWNER,SKILLED));
        for(String id:db.queryForList("SELECT admitted_request_id FROM agent_task_bounty_bootstrap_outbox",String.class)) {
            var request=discussionTurns.getRequest(TENANT,OWNER,CLIENT,id);
            assertEquals("COMPLETED",request.state());assertEquals(1,request.turns().size());
            var turn=request.turns().getFirst();assertEquals("FINAL_PERSISTED",turn.state());
            assertNotNull(turn.finalMessageId());assertEquals(replies.remove(turn.dispatchId()),turn.finalMessageId());
            var conversation=request.conversationId();long generation=Long.parseLong(request.conversationGeneration());
            var scope=new cn.jia.chat.deliberation.ChatTypedDeliberationStore.Scope(TENANT,OWNER,CLIENT,conversation,generation);
            long revision=Long.parseLong(request.requestRevision());
            assertNull(reviewContexts.require(scope,id,revision));
            var foreign=new cn.jia.chat.deliberation.ChatTypedDeliberationStore.Scope("0",OWNER,CLIENT,conversation,generation);
            assertThrows(IllegalStateException.class,()->reviewContexts.require(foreign,id,revision));
            var original=db.queryForMap("SELECT task_id,assignment_revision FROM agent_task_bounty_bootstrap_outbox WHERE admitted_request_id=?",id);
            String taskId=(String)original.get("task_id");
            var review=reviewReads.read(new ChatDeliveryReviewContract.Scope(TENANT,CLIENT,OWNER),taskId);
            assertEquals(taskId,review.taskId());assertEquals(original.get("assignment_revision").toString(),review.assignmentRevision());
            assertNull(review.currentDelivery());assertNull(review.pendingOperation());
            var view=discussionFinals.readActionIfPresent(scope,id,turn.turnId(),revision,"CHAT");
            assertNull(view.get("submissionProgress"));
            assertEquals("READY",view.get("state"));var answer=(Map<?,?>)view.get("outcome");
            assertEquals(turn.finalMessageId(),answer.get("assistantMessageId"));assertEquals(false,answer.get("deliverable"));
            assertEquals(review.assignmentRevision(),answer.get("assignmentRevision"));
            assertFalse(answer.containsKey("messageSource"));
            var exactSource=new SelectedOutputFinalizationDigest.MessageSource(turn.turnId(),turn.finalMessageId(),
                    turn.contextSnapshotId(),(String)answer.get("finalDigest"));
            var command=new ChatCompletedMessageSourceService.Command(taskId,conversation,Long.parseLong(review.assignmentRevision()),
                    id,exactSource,ChatDeliveryReviewContract.sha((String)answer.get("text")),"议事成果 1","result");
            assertEquals(ChatDeliberationException.Reason.NOT_FOUND_OR_FORBIDDEN,assertThrows(ChatDeliberationException.class,
                    ()->messageSources.resolve(new ChatSelectedOutputFinalizationService.Scope(TENANT,CLIENT,OWNER),command)).reason());
            assertEquals(ChatDeliberationException.Reason.NOT_FOUND_OR_FORBIDDEN,assertThrows(ChatDeliberationException.class,
                    ()->discussionAuthority.incoming("0",CLIENT,provider(SKILLED),SKILLED,turn.dispatchId())).reason());
            assertEquals(ChatDeliberationException.Reason.NOT_FOUND_OR_FORBIDDEN,assertThrows(ChatDeliberationException.class,
                    ()->discussionAuthority.incoming(TENANT,"other",provider(SKILLED),SKILLED,turn.dispatchId())).reason());
            var events=discussionTurns.replayEvents(TENANT,OWNER,CLIENT,conversation,generation,0,50).stream()
                    .filter(e->"agent_message".equals(e.getEventType())).toList();
            assertEquals(1,events.size());assertEquals(turn.turnId(),events.getFirst().getTurnId());
            assertEquals(turn.dispatchId(),events.getFirst().getDispatchId());
            for(String other:List.of(provider(SKILLED),"owner-a")) {
                assertThrows(ChatSelectedOutputFinalizationStore.Missing.class,
                        ()->reviewReads.read(new ChatDeliveryReviewContract.Scope(TENANT,CLIENT,other),taskId));
                assertEquals(ChatDeliberationException.Reason.NOT_FOUND_OR_FORBIDDEN,assertThrows(ChatDeliberationException.class,
                        ()->discussionTurns.getRequest(TENANT,other,CLIENT,id)).reason());
                assertEquals(ChatDeliberationException.Reason.NOT_FOUND_OR_FORBIDDEN,assertThrows(ChatDeliberationException.class,
                        ()->discussionTurns.replayEvents(TENANT,other,CLIENT,conversation,generation,0,50)).reason());
            }
        }
        assertTrue(replies.isEmpty());assertEquals(1981,balance("test-wallet"));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD'",Integer.class));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM chat_typed_review_context",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM chat_dispatch_outbox WHERE event_type='DELIVERY_REQUESTED'",Integer.class));
        for(String table:List.of("chat_selected_output_finalization","agent_task_formal_delivery","chat_task_delivery_review_operation"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        System.out.println("POINT_REVIEW frozen=4 foreignDenied=8 promotionDenied=4 submissions=0 deliveries=0 decisions=0");
        System.out.println("POINT_REPLIES confirmed=4 duplicates=4 replayOnly=4 heldWen=19");
    }

    // The overview quick form uses the atomic v2 endpoint, not HallDraftEditor. Only
    // public recommendation/quote envelopes leave this test, never the creation or edit receipt.
    private Map<String,Object> createColdQuickRequest(String text) throws Exception {
        var body=new HashMap<String,Object>();
        body.put("title",text);body.put("description",text);body.put("attachments",List.of());
        body.put("requiredAbilities",null);body.put("reward",null);
        String key=UUID.randomUUID().toString();
        var receipt=request(CREATE,key,body,OWNER,PAYER,201);
        assertEquals(Set.of("schemaVersion","operationId","taskId","requirementRevision","state","attachments","task"),receipt.keySet());
        assertEquals(2,receipt.get("schemaVersion"));assertEquals("COMMITTED",receipt.get("state"));
        assertEquals("1",receipt.get("requirementRevision"));assertEquals(List.of(),receipt.get("attachments"));
        String id=(String)receipt.get("taskId"),path="@/agent/tasks/"+id;
        var task=(Map<?,?>)receipt.get("task");
        assertEquals(id,task.get("id"));assertEquals("0",task.get("taskVersion"));assertEquals("open",task.get("status"));
        assertEquals(text,task.get("title"));assertEquals(text,task.get("description"));
        assertEquals(receipt.get("operationId"),request(CREATE+"/request",key,null,OWNER,PAYER,200).get("operationId"));
        request(CREATE+"/request",key,null,lead,"user-"+lead,404);
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_task_meta",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_personal_workspace_task_file_link WHERE task_id=?",Integer.class,id));
        inlineQueryTitles.add("事项: "+text);
        var ids=List.of("agt_"+"a".repeat(32),SKILLED);
        request(path+"/team/options","",null,OWNER,PAYER,403);
        var view=request(path+"/requirements/edit?includeScopeOptions=true","",null,OWNER,PAYER,200);
        assertEquals(List.of(),view.get("scopeOptions"));assertNull(view.get("confirmedScope"));
        var cold=request(path+"/quotes","quick-cold",Map.of("expectedTaskVersion","0","agentIds",ids),OWNER,PAYER,200);
        verifyHallSelection(id,"0","quick-cold",cold,false);
        assertQuickFallback(cold);
        assertEquals(0,search.encodes.get());assertUnsigned();
        System.out.println("QUICK_COLD external=2 evidence=0 options=0 encodes=0 charges=0");
        return cold;
    }
    private void assertQuickFallback(Map<String,Object> result) {
        var rows=(List<Map<String,Object>>)result.get("quotes");
        assertEquals(2,rows.size());
        for (var row:rows) {
            assertEquals("FIXED_FALLBACK",((Map<?,?>)row.get("estimateSummary")).get("method"));
            assertEquals("1",((Map<?,?>)row.get("amount")).get("amountMinor"));
        }
    }
    private String confirmQuickRequest(PointClient client,Map<String,Object> cold) throws Exception {
        String id=(String)cold.get("taskId"),path="@/agent/tasks/"+id;
        assertEquals(5,db.queryForObject("SELECT COUNT(*) FROM agent_task_meta",Integer.class));
        var ids=List.of("agt_"+"a".repeat(32),SKILLED);
        var original=Map.<String,Object>of("expectedTaskVersion","0","agentIds",ids);
        var before=request(path+"/quotes","quick-before-scope",original,OWNER,PAYER,200);
        verifyHallSelection(id,"0","quick-before-scope",before,true);
        assertQuickFallback(before);
        assertEquals(cold,request(path+"/quotes","quick-cold",original,OWNER,PAYER,200));
        confirmInline(path,"quick",QUICK_NOTICE);
        var after=request(path+"/quotes","quick-after-scope",Map.of("expectedTaskVersion","1","agentIds",ids),OWNER,PAYER,200);
        verifyHallSelection(id,"quick-after-scope",after,true);
        var price=assertScopedPrice(after,id,4);
        assertEquals(1981,balance("test-wallet"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE task_id=?",Integer.class,id));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_task_execution_grant WHERE task_id=?",Integer.class,id));
        System.out.println("QUICK_REQUEST v2=1 inputs=0 external=2 matched=1 fallbackWen=1 scopedWen=4 charges=0 grants=0");
        return verifyAutomaticDiscussion(client,"format",id,price,5,4);
    }

    private Map<String,Object> receiveDiscussion(String task,String agent,ManagedOrderSkill.Provider channel,int start,boolean formatText) throws Exception {
        ResidentQueue.await("single dispatch",()->1==db.queryForObject(
                "SELECT COUNT(*) FROM chat_dispatch_outbox WHERE status='AWAITING_ACK'",Integer.class));
        var event=db.queryForMap("""
                SELECT o.event_id,o.dispatch_id,b.admitted_request_id,b.assignment_revision FROM chat_dispatch_outbox o
                JOIN chat_turn t ON t.turn_id=o.turn_id AND t.dispatch_id=o.dispatch_id
                JOIN agent_task_bounty_bootstrap_outbox b ON b.admitted_request_id=t.request_id
                WHERE o.tenant_id=? AND o.owner_jiacn=? AND o.client_id=? AND b.task_id=? AND t.target_agent_id=?
                AND o.status='AWAITING_ACK' AND o.attempt_count=1
                """,TENANT,OWNER,CLIENT,task,agent);
        String dispatch=(String)event.get("dispatch_id"),request=(String)event.get("admitted_request_id");
        String other=agent.equals(SKILLED)?SECOND_AGENT:SKILLED;
        assertEquals(ChatDeliberationException.Reason.NOT_FOUND_OR_FORBIDDEN,assertThrows(ChatDeliberationException.class,
                ()->discussionAuthority.incoming(TENANT,CLIENT,provider(other),other,dispatch)).reason());
        channel.exchangeDiscussion(start,Map.of((String)event.get("event_id"),dispatch));
        var replies=channel.replyToDiscussions(List.of(dispatch),formatText);
        var turn=discussionTurns.getRequest(TENANT,OWNER,CLIENT,request).turns().getFirst();
        assertEquals(dispatch,turn.dispatchId());assertEquals(replies.get(dispatch),turn.finalMessageId());
        return event;
    }

    private tools.jackson.databind.JsonNode readSubmittedText(PointClient client,String task,String text,String agent,
            ManagedOrderSkill.Provider channel,int start) throws Exception {
        var event=receiveDiscussion(task,agent,channel,start,true);
        String request=(String)event.get("admitted_request_id");
        var turn=discussionTurns.getRequest(TENANT,OWNER,CLIENT,request).turns().getFirst();
        String result="# 通知\n\n"+text+"\n";
        assertEquals(result,db.queryForObject("""
                SELECT m.content FROM chat_message m JOIN chat_typed_outcome o ON o.assistant_message_id=m.id
                WHERE o.task_id=? AND o.turn_id=? AND o.delivery_target_agent_id=? AND o.kind='ANSWER' AND m.id=?
                """,String.class,task,turn.turnId(),agent,turn.finalMessageId()));
        ResidentQueue.await("formal delivery",()->{
            var row=db.queryForMap("SELECT status,last_error FROM chat_dispatch_outbox WHERE event_type='DELIVERY_REQUESTED' AND turn_id=?",turn.turnId());
            assertNull(row.get("last_error"),"formal delivery relay");
            assertNotEquals("DEAD",row.get("status"));return "SENT".equals(row.get("status"));
        });
        for(String table:List.of("chat_selected_output_finalization","agent_selected_output_finalization","agent_task_formal_delivery"))
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE task_id=?",Integer.class,task),table);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM chat_task_delivery_review_operation WHERE task_id=?",Integer.class,task));
        String path="/agent/tasks/"+task+"/delivery-review-";
        var view=client.call(path+"context",null,null,OWNER,PAYER,200,"E0");
        assertEquals("REVIEWING",view.path("taskState").asText());
        assertEquals(event.get("assignment_revision").toString(),view.path("assignmentRevision").asText());
        var batch=view.path("currentDelivery");assertEquals("SUBMITTED",batch.path("state").asText());
        assertEquals(2,batch.path("items").size());
        var items=new HashMap<String,tools.jackson.databind.JsonNode>();
        for(var item:batch.path("items"))assertNull(items.put(item.path("displayRole").asText(),item));
        assertEquals(Set.of("MANIFEST","RESULT"),items.keySet());var output=items.get("RESULT");
        assertEquals(ChatDeliveryReviewContract.sha(result),output.path("contentHash").asText());
        var source=output.path("source");assertEquals("COMPLETED_MESSAGE",source.path("kind").asText());
        assertEquals(request,source.path("requestId").asText());var message=source.path("messageSource");
        assertEquals(turn.turnId(),message.path("turnId").asText());assertEquals(turn.finalMessageId(),message.path("messageId").asText());
        assertEquals(turn.contextSnapshotId(),message.path("snapshotId").asText());
        assertArrayEquals(result.getBytes(StandardCharsets.UTF_8),readDeliveryFiles(client,view));
        var command=ChatDeliveryReviewContract.body(acceptance(view));
        for(String actor:List.of("owner-a","owner-b")) {
            client.call(path+"context",null,null,actor,"user-"+actor,404,"DELIVERY_REVIEW_NOT_FOUND");
            client.call(path+"operations","other-review",command,actor,"user-"+actor,404,"DELIVERY_REVIEW_NOT_FOUND");
        }
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM chat_task_delivery_review_operation WHERE task_id=?",Integer.class,task));
        return view;
    }

    // Use the same task catalog and pinned downloads as the hall, not a storage-service shortcut.
    private byte[] readDeliveryFiles(PointClient client,tools.jackson.databind.JsonNode view) throws Exception {
        String task=view.path("taskId").asText(),base="/agent/tasks/"+task+"/deliverables";
        String list=base+"?limit=100";
        var catalog=client.call(list,null,null,OWNER,PAYER,200,"E0").path("items");
        assertEquals(2,catalog.size());
        var entries=new HashMap<String,tools.jackson.databind.JsonNode>();
        for(var row:catalog)assertNull(entries.put(row.path("artifactId").asText(),row));
        for(String actor:List.of("owner-a","owner-b"))
            client.call(list,null,null,actor,"user-"+actor,404,"DELIVERABLE_NOT_FOUND");
        var files=new HashMap<String,byte[]>();
        for(var pin:view.path("currentDelivery").path("items")) {
            String id=pin.path("artifactId").asText(),role=pin.path("displayRole").asText();
            var entry=entries.remove(id);assertNotNull(entry);
            assertEquals(task,entry.path("taskId").asText());
            assertEquals(pin.path("contentHash"),entry.path("contentHash"));
            int version=entry.path("artifactVersion").asInt();
            assertEquals(pin.path("artifactVersion").asText(),Integer.toString(version));
            assertEquals("RESULT".equals(role)?"text/plain":"application/json",entry.path("contentMimeType").asText());
            String versions=base+"/"+id+"/versions/",route=versions+version+"/content";
            assertNull(files.put(role,client.download(route,entry)));
            client.call(versions+(version+1)+"/content",null,null,OWNER,PAYER,404,"DELIVERABLE_NOT_FOUND");
            for(String actor:List.of("owner-a","owner-b"))
                client.call(route,null,null,actor,"user-"+actor,404,"DELIVERABLE_NOT_FOUND");
        }
        var manifest=new ObjectMapper().readTree(files.get("MANIFEST"));
        assertEquals(task,manifest.path("taskId").asText());
        var selected=manifest.path("selectedOutputs");assertEquals(1,selected.size());
        byte[] bytes=files.get("RESULT");
        assertEquals(bytes.length,selected.get(0).path("byteLength").asLong());
        assertEquals(shaBytes(bytes),selected.get(0).path("sha256").asText());
        System.out.println("OWNER_FILES catalog=2 downloaded=2 wrongVersionDenied=2 providerDenied=6");
        return bytes;
    }

    private ChatDeliveryReviewContract.Accept acceptance(tools.jackson.databind.JsonNode view) {
        var batch=view.path("currentDelivery");
        return new ChatDeliveryReviewContract.Accept(batch.path("deliveryId").asText(),view.path("taskVersion").asLong(),
                batch.path("deliveryVersion").asLong(),view.path("assignmentRevision").asLong(),batch.path("batchSha256").asText());
    }

    // Fulfil the very same home order created before the external provider installed the skill.
    private String deliverFormattedText(PointClient client,Map<String,Object> cold) throws Exception {
        String text=QUICK_NOTICE;
        int start=managed.frameCount();
        String task=confirmQuickRequest(client,cold);
        assertEquals(1977,balance("test-wallet"));
        var view=readSubmittedText(client,task,text,SKILLED,managed,start);
        var batch=view.path("currentDelivery");String path="/agent/tasks/"+task+"/delivery-review-";
        System.out.println("POINT_TEXT confirmed=1 duplicates=1 typed=1 heldWen=23");
        System.out.println("POINT_SUBMITTED batches=1 manifest=1 result=1 exactBytes=1 decisions=0");
        var accept=acceptance(view);
        var command=ChatDeliveryReviewContract.body(accept);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM chat_task_delivery_review_operation",Integer.class));
        var changed=new HashMap<>(command);changed.put("batchSha256","0".repeat(64));
        client.call(path+"operations","wrong-digest",changed,OWNER,PAYER,409,"DELIVERY_REVIEW_CONFLICT");
        assertEquals(5,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD'",Integer.class));
        assertEquals(7,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        String key="accept-text";
        int before=db.queryForObject("SELECT COUNT(*) FROM agent_task_event WHERE task_id=?",Integer.class,task);
        failAfterAcceptanceEvent.set(true);
        client.call(path+"operations",key,command,OWNER,PAYER,503,"DELIVERY_REVIEW_STORAGE_UNAVAILABLE");
        assertFalse(failAfterAcceptanceEvent.get());
        var pending=client.call(path+"operations/request",key,null,OWNER,PAYER,200,"E0");
        var recovery=client.call(path+"context",null,null,OWNER,PAYER,200,"E0");
        assertEquals(pending.path("operationId"),recovery.path("pendingOperation").path("operationId"));
        assertEquals(List.of("VIEW","CHECK_OPERATION"),new ObjectMapper().convertValue(recovery.path("currentDelivery").path("allowedActions"),List.class));
        assertEquals("PROCESSING",pending.path("state").asText());assertEquals("REVIEWING",pending.path("taskState").asText());
        assertEquals("SUBMITTED",pending.path("deliveryState").asText());
        assertEquals(view.path("taskVersion"),pending.path("taskVersion"));assertEquals(batch.path("deliveryVersion"),pending.path("deliveryVersion"));
        client.call(path+"operations",key,changed,OWNER,PAYER,409,"DELIVERY_REVIEW_IDEMPOTENCY_CONFLICT");
        assertEquals(before,db.queryForObject("SELECT COUNT(*) FROM agent_task_event WHERE task_id=?",Integer.class,task));
        assertEquals("submitted",db.queryForObject("SELECT status FROM agent_task_work_item WHERE task_id=?",String.class,task));
        assertEquals(5,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD' AND terminal_transaction_id IS NULL",Integer.class));
        assertEquals(7,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        assertEquals(1977,balance("test-wallet"));
        // Both clients explicitly resume the original approval. GET and a changed body cannot resume it.
        var startReviews=new CyclicBarrier(2);
        Callable<tools.jackson.databind.JsonNode> resume=()->{
            startReviews.await(10,TimeUnit.SECONDS);
            return client.call(path+"operations",key,command,OWNER,PAYER,200,"E0");
        };
        tools.jackson.databind.JsonNode receipt;
        try(var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(resume);var second=pool.submit(resume);
            receipt=first.get(30,TimeUnit.SECONDS);assertEquals(receipt,second.get(30,TimeUnit.SECONDS));
        }
        assertEquals(pending.path("operationId"),receipt.path("operationId"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_task_event WHERE task_id=? AND event_type=?",
                Integer.class,task,cn.jia.agent.common.TaskEventType.FORMAL_DELIVERY_ACCEPTED));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM chat_task_delivery_review_operation WHERE task_id=? AND state='COMMITTED'",Integer.class,task));
        System.out.println("POINT_RECOVERY rolledBack=1 readOnly=1 conflictingBody=1 sameKeyResumes=2 acceptedEvents=1");
        assertEquals("COMMITTED",receipt.path("state").asText());assertEquals("ACCEPTED",receipt.path("deliveryState").asText());
        assertEquals("COMPLETED",receipt.path("taskState").asText());assertEquals(accept.deliveryId(),receipt.path("deliveryId").asText());
        assertEquals(receipt,client.call(path+"operations",key,command,OWNER,PAYER,200,"E0"));
        assertEquals(receipt,client.call(path+"operations/request",key,null,OWNER,PAYER,200,"E0"));
        client.call(path+"operations",key,changed,OWNER,PAYER,409,"DELIVERY_REVIEW_IDEMPOTENCY_CONFLICT");
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM economy_task_charge WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?
                 AND payer_user_id=? AND amount_wen=4 AND state='CAPTURED' AND terminal_transaction_id IS NOT NULL
                """,Integer.class,TENANT,CLIENT,OWNER,task,PAYER));
        assertEquals(8,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE state='HELD'",Integer.class));
        assertEquals(1977,balance("test-wallet"));assertInstallationSettled();
        var completed=client.call(path+"context",null,null,OWNER,PAYER,200,"E0");
        assertEquals("COMPLETED",completed.path("taskState").asText());
        assertEquals("ACCEPTED",completed.path("currentDelivery").path("state").asText());
        assertEquals(batch.path("deliveryId"),completed.path("currentDelivery").path("deliveryId"));
        assertEquals(List.of("VIEW"),new ObjectMapper().convertValue(completed.path("currentDelivery").path("allowedActions"),List.class));
        assertEquals(receipt,client.call(path+"operations/"+receipt.path("operationId").asText(),null,null,OWNER,PAYER,200,"E0"));
        var wire=Map.<String,Object>of("submitted",view,"command",command,"pending",pending,"recovery",recovery,
                "receipt",receipt,"completed",completed);
        assertFalse(new ObjectMapper().writeValueAsString(wire).contains(text));
        exportHallWire("text-review",wire);
        System.out.println("POINT_ACCEPTED committed=1 replay=1 foreignDenied=6 wrongDigest=1 capturedWen=4 heldWen=19");
        return task;
    }

    // No direct call to the handler, claim, admission or reconciliation for either order.
    private String verifyAutomaticDiscussion(PointClient client,String key,String text,int count,int completed) throws Exception {
        String id=submitHallTask(key,text,List.of()),path="/agent/tasks/"+id;
        confirmInline("@"+path,key,text);
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",List.of("agt_"+"a".repeat(32),SKILLED));
        assertRanked(request("@"+path+"/recommend","",Map.of("expectedTaskVersion","1"),OWNER,PAYER,200),true);
        var price=assertScopedPrice(request("@"+path+"/quotes",key+"-quote",intent,OWNER,PAYER,200),id,4);
        return verifyAutomaticDiscussion(client,key,id,price,count,completed);
    }
    private String verifyAutomaticDiscussion(PointClient client,String key,String id,Map<?,?> price,int count,int completed) throws Exception {
        String path="/agent/tasks/"+id,point=path+"/point-and-deliberate",action="installed-skill-"+key;
        var body=client.command(id,price);
        var initial=client.call(point,action,body,OWNER,PAYER,200,"E0");
        assertEquals(id,initial.path("taskId").asText());assertEquals(SKILLED,initial.path("targetAgentId").asText());
        if ("backlog".equals(key)) {
            assertEquals("PENDING",initial.path("bootstrapState").asText());assertFalse(bootstrap.isRecoveryIdle());
            assertDiscussionCount(count-1);
            discussionRelay.onApplicationReady(null);
        }
        verifyAdmittedDiscussion(client,id,price,point,action,body,initial);
        assertDiscussionCount(count,completed);
        return id;
    }
    // The live relay can claim the bootstrap between POST and GET. Compare the stable grant
    // across admission, then the entire admitted operation on replay.
    private void verifyAdmittedDiscussion(PointClient client,String id,Map<?,?> price,String point,String action,
            Map<String,Object> body,tools.jackson.databind.JsonNode initial) throws Exception {
        ResidentQueue.await("committed discussion admission",()->{
            assertTrue(discussionRelay.isRunning());return bootstrap.isRecoveryIdle();
        });
        var receipt=client.call(point+"/request",action,null,OWNER,PAYER,200,"E0");
        assertEquals("ADMITTED",receipt.path("bootstrapState").asText());
        assertFalse(initial.path("grantId").asText().isBlank());
        for(String field:List.of("taskId","targetAgentId","grantId","bootstrapId","assignmentRevision","inputs"))
            assertEquals(initial.path(field),receipt.path(field),field);
        assertEquals(receipt,client.call(point,action,body,OWNER,PAYER,200,"E0"));
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM economy_task_charge WHERE tenant_id=? AND client_id=? AND owner_jiacn=?
                AND task_id=? AND quote_id=? AND amount_wen=4 AND state='HELD'
                """,Integer.class,TENANT,CLIENT,OWNER,id,price.get("quoteId")));
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM chat_typed_admission WHERE tenant_id=? AND client_id=? AND owner_jiacn=?
                AND task_id=? AND conversation_id=? AND request_id=? AND JSON_LENGTH(source_catalog_json)=0
                """,Integer.class,TENANT,CLIENT,OWNER,id,receipt.path("conversationId").asText(),receipt.path("initialRequestId").asText()));
    }

    private ChatBountyBootstrapAdmissionService wireDiscussion(SqlSessionTemplate sql,AgentTaskMutationTransaction tx,AgentTaskMetaDaoImpl meta,
            TaskAssigneeAuthorityService guards,PersonalWorkspaceExecutionDao executions,
            ChatActionCapabilityService caps,TaskLinkedMaterialReader reader,cn.jia.core.security.FixedTenantAdmissionPolicy partition,
            AgentTaskMemberDao members,AgentTaskWorkItemDao work,AgentTaskEventWriter writer,TaskBillingService billing,
            AgentTaskExecutionGrantDao grants,TeamClose close) {
        var schema=new ResourceDatabasePopulator();
        for(String name:List.of("chat-deliberation-schema","chat-native-execution-v6","chat-typed-deliberation-schema-v1","chat-task-dispatch-origin-v1","task-thread-schema",
                "chat-selected-output-finalization-v1","chat-task-delivery-review-v1","chat-typed-review-context-v1"))
            schema.addScript(new org.springframework.core.io.ClassPathResource("db/"+name+".sql"));
        schema.execute(db.getDataSource());
        var conversations=wire(new cn.jia.chat.dao.impl.ChatConversationDaoImpl(),sql.getMapper(cn.jia.chat.mapper.ChatConversationMapper.class));
        var messages=wire(new cn.jia.chat.dao.impl.ChatMessageDaoImpl(),sql.getMapper(cn.jia.chat.mapper.ChatMessageMapper.class));
        var bindings=new cn.jia.chat.deliberation.ChatBountyBindingStore(db);
        var discussions=new ChatBountyConversationService(bindings,conversations,assignments);
        var dao=new cn.jia.chat.deliberation.ChatDeliberationDaoImpl(sql.getMapper(cn.jia.chat.deliberation.ChatDeliberationMapper.class));
        var dispatch=new ChatDispatchAuthorityService(sql.getMapper(cn.jia.chat.deliberation.ChatDispatchAuthorityMapper.class),dao,guards,assignments,tx);
        dispatch.setRequirements(snapshots);dispatch.setPricingProfiles(pricing.profiles);
        discussionAuthority=dispatch;
        var outbox=new ChatDeliberationOutboxService(dao,partition);
        var deliberation=new ChatDeliberationService(dao,conversations,messages,details);
        deliberation.setDispatchAuthority(dispatch);
        deliberation.setContextHistory(sql.getMapper(cn.jia.chat.deliberation.ChatContextHistoryMapper.class));
        deliberation.setTaskMembers(new cn.jia.agent.service.usage.TaskDiscussionMembershipService(executions));
        var outcomes=new cn.jia.chat.deliberation.JdbcChatTypedDeliberationStore(db);
        var rows=new AgentTaskFormalDeliveryDaoImpl(sql.getMapper(AgentTaskFormalDeliveryMapper.class));
        var deliveries=transactional(new AgentTaskFormalDeliveryReadServiceImpl(rows,meta,partition),AgentTaskFormalDeliveryReadService.class);
        var beans=services.getBeanFactory();
        var rawOperations=new ChatSelectedOutputFinalizationStore(db);beans.autowireBean(rawOperations);
        var operations=transactional(rawOperations,ChatSelectedOutputFinalizationStore.class);
        var reviews=new ChatTaskDeliveryReviewReadService(db,deliveries,operations);beans.autowireBean(reviews);
        reviewReads=transactional(reviews,ChatTaskDeliveryReviewReadService.class);
        reviewContexts=transactional(new ChatTypedReviewContextStore(db),ChatTypedReviewContextStore.class);
        deliberation.setReviewContexts(transactional(new ChatTypedReviewContextService(reviewReads,reviewContexts,outcomes),ChatTypedReviewContextService.class));
        var finalService=new ChatActionFinalService(outcomes,dao,new cn.jia.chat.handler.TypedInspectionSessionRegistry());
        finalService.setReviewContextStore(reviewContexts);
        var finals=transactional(finalService,ChatActionFinalService.class);
        deliberation.setActionFinals(finals);
        discussionFinals=finals;
        var turns=transactional(deliberation,ChatDeliberationService.class);
        discussionTurns=turns;
        messageSources=transactional(new ChatCompletedMessageSourceService(turns,outcomes,finals,
                new ChatCompletedMessageSourceStore(db),partition),ChatCompletedMessageSourceService.class);
        var artifacts=new AgentTaskArtifactDaoImpl(sql.getMapper(AgentTaskArtifactMapper.class));
        var collaboration=new AgentTaskCollaborationServiceImpl(meta,members,work,
                new AgentTaskRequestDaoImpl(sql.getMapper(AgentTaskRequestMapper.class)),artifacts,
                new FileSystemAgentTaskArtifactStorage(workspaceDirectory.resolve("results"),16L*1024*1024),tx,writer);
        ReflectionTestUtils.setField(collaboration,"teams",store);
        var contents=transactional(collaboration,AgentTaskCollaborationServiceImpl.class);
        deliverables=new AgentTaskDeliverableController(contents,contents);
        var leaseService=new AgentWorkItemLeaseServiceImpl(members,work,tx,writer,900000);
        leaseService.setAssigneeAuthority(guards);
        var leases=transactional(leaseService,AgentWorkItemLeaseService.class);
        var dependencies=transactional(new AgentWorkItemDependencyServiceImpl(work,tx,writer),AgentWorkItemDependencyService.class);
        AgentTaskEventWriter stateWriter=command->{
            var event=writer.append(command);
            if(cn.jia.agent.common.TaskEventType.TASK_CANCELLED.equals(command.getEventType())
                    && failAfterCancelEvent.compareAndSet(true,false)) {
                assertEquals("RELEASED",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,command.getTaskId()));
                assertEquals("REVOKED",db.queryForObject("SELECT state FROM agent_task_execution_grant WHERE task_id=?",String.class,command.getTaskId()));
                throw new org.springframework.dao.DataAccessResourceFailureException("isolated cancellation event fault");
            }
            return event;
        };
        var states=transactional(new AgentTaskStateServiceImpl(meta,members,work,tx,stateWriter,dependencies),AgentTaskStateService.class);
        var submit=new AgentTaskFormalDeliveryServiceImpl(leases,artifacts,rows,work,meta,tx,writer,partition);
        submit.setTeams(store);
        var benchmarks=transactional(new cn.jia.economy.service.impl.TaskBenchmarkAdmissionService(
                sql.getMapper(cn.jia.economy.mapper.TaskBenchmarkMapper.class),new ObjectMapper()),TaskBenchmarkAdmission.class);
        // These discussions have no unfinished native executions or paid provider attempts.
        nativeCancellation=mock(SkillExecutionService.class);
        var stops=transactional(new TaskExecutionCancellationServiceImpl(executions,nativeCancellation),TaskExecutionCancellationService.class);
        var consents=transactional(new AgentTaskProviderCostConsentServiceImpl(
                new AgentTaskProviderCostConsentDaoImpl(sql.getMapper(AgentTaskProviderCostConsentMapper.class)),
                assignments,tx,mock(ControlledImageProviderOperatorPolicy.class),new ObjectMapper()),AgentTaskProviderCostConsentService.class);
        cancellation=new AgentTaskCancellationServiceImpl(tx,states,work,grants,
                new AgentTaskCancellationDaoImpl(sql.getMapper(AgentTaskCancellationMapper.class)),billing,benchmarks,
                stops,turns,leases,consents,executions);
        cancellation.setTeamClose(close);
        AgentTaskEventWriter decisionWriter=command->{
            var event=writer.append(command);
            if(cn.jia.agent.common.TaskEventType.FORMAL_DELIVERY_ACCEPTED.equals(command.getEventType())
                    && failAfterAcceptanceEvent.compareAndSet(true,false)) {
                assertEquals("CAPTURED",db.queryForObject("SELECT state FROM economy_task_charge WHERE task_id=?",String.class,command.getTaskId()));
                assertEquals("accepted",db.queryForObject("SELECT state FROM agent_task_formal_delivery WHERE task_id=?",String.class,command.getTaskId()));
                throw new org.springframework.dao.DataAccessResourceFailureException("isolated acceptance event fault");
            }
            return event;
        };
        var decide=new AgentTaskFormalDeliveryDecisionServiceImpl(rows,meta,members,work,tx,decisionWriter,billing,benchmarks,executions,partition);
        decide.setTeams(store);
        var decisions=transactional(decide,AgentTaskFormalDeliveryDecisionService.class);
        var promotion=new AgentSelectedOutputFinalizationServiceImpl(db,tx,assignments,leases,states,contents,
                transactional(submit,AgentTaskFormalDeliveryService.class),deliveries,new ObjectMapper(),contents,partition);
        promotion.setTeams(store);promotion.setDecisions(decisions);
        beans.registerSingleton("textFinalization",new ChatSelectedOutputFinalizationService(operations,turns,
                new cn.jia.chat.deliberation.ChatInteractionStepStore(db),ordinaryInbox,promotion,messageSources,assignments,partition));
        var reviewStore=new ChatTaskDeliveryReviewStore(db);beans.autowireBean(reviewStore);
        var records=transactional(reviewStore,ChatTaskDeliveryReviewStore.class);
        var decisionTx=new ChatTaskDeliveryReviewTransaction(tx,records,deliveries,decisions,reviewReads);beans.autowireBean(decisionTx);
        reviewDecisions=new ChatTaskDeliveryReviewService(records,transactional(decisionTx,ChatTaskDeliveryReviewTransaction.class),operations);
        outbox.setDispatchAuthority(dispatch);outbox.setDeliberation(turns);
        discussionOutbox=transactional(outbox,ChatDeliberationOutboxService.class);
        management.handler.setChatDeliberationService(turns);
        management.handler.setChatDispatchAuthority(dispatch);
        management.handler.setChatDeliberationOutboxService(discussionOutbox);
        var broker=new ChatConversationEventBroker();
        var live=new cn.jia.chat.service.impl.ChatConversationServiceImpl(conversations,messages,
                new cn.jia.chat.dao.impl.AgentTaskThreadDaoImpl(sql.getMapper(cn.jia.chat.mapper.AgentTaskThreadMapper.class)),broker,bindings,details);
        dispatchOrigins=transactional(new ChatTaskDispatchOriginService(discussionOutbox,
                new cn.jia.chat.deliberation.ChatTaskDispatchOriginStore(db)),ChatTaskDispatchOriginService.class);
        var conversationsApi=transactional(live,ChatConversationService.class);
        management.handler.setChatConversationService(conversationsApi);
        sender=new ChatDeliberationOutboxRelay(discussionOutbox,turns,management.handler,new BuiltinHallAgentSupport(details),broker,
                conversationsApi,mock(org.springframework.ai.chat.client.ChatClient.class));
        var scopes=new JuyitingConversationScopeService(new BuiltinHallAgentSupport(details),details);
        beans.registerSingleton("discussionFinals",finals);beans.registerSingleton("discussionTurns",turns);
        var submissions=transactional(new ChatDeliverySubmissionService(dao,outcomes,beans.getBeanProvider(ChatActionFinalService.class),
                reviewContexts,operations,beans.getBeanProvider(ChatSelectedOutputFinalizationService.class),reviewReads,tx,bindings,conversations,
                scopes,discussionOutbox,beans.getBeanProvider(ChatDeliberationService.class)),ChatDeliverySubmissionService.class);
        finalService.setDeliverySubmissions(submissions);sender.setDeliverySubmissions(submissions);
        var context=new ChatTypedDeliberationContextService(db,ready,()->cn.jia.chat.config.ChatTypedDeliberationReadiness.Readiness.READY,caps,true);
        context.setDispatchAuthority(dispatch);context.setMaterials(reader);
        discussionContext=context;
        var typed=new ChatTypedDiscussionAdmissionService(tx,bindings,conversations,
                scopes,deliberation,dao,context,
                new ChatTypedDeliberationService(outcomes),finals,partition);
        typed.setSkillGrants(assignments);typed.setDispatchAuthority(dispatch);
        var entry=new ChatBountyBootstrapAdmissionService(snapshots,discussions,conversations,messages,dao,
                new cn.jia.chat.deliberation.ChatInteractionStepStore(db),broker,new ObjectMapper(),
                transactional(typed,ChatTypedDiscussionAdmissionService.class),partition);
        entry.setDispatchAuthority(dispatch);
        return transactional(entry,ChatBountyBootstrapAdmissionService.class);
    }

    // Use only signed intents and committed Chat receipts. The delivery relay is not ready yet.
    private void admitSignedOrders(PointClient client,Map<String,String> keys,Map<String,String> grants) throws Exception {
        long now=System.currentTimeMillis();
        for(String[] other:List.of(new String[]{"0",CLIENT},new String[]{TENANT,"other"}))
            assertThrows(IllegalArgumentException.class,()->bootstrap.claimNext(
                    new AgentTaskExecutionGrantService.Scope(other[0],other[1],OWNER),"relay",now));
        assertNull(bootstrap.claimNext(new AgentTaskExecutionGrantService.Scope(TENANT,CLIENT,"owner-a"),"relay",now));
        var remaining=new java.util.HashSet<>(keys.keySet());
        var tx=new org.springframework.transaction.support.TransactionTemplate(transactions);
        for(int index=0;index<keys.size();index++) {
            var claim=bootstrap.claimNextAvailable("relay",System.currentTimeMillis());
            assertNotNull(claim);String task=claim.taskId();assertTrue(remaining.remove(task));
            assertEquals(grants.get(task),claim.grantId());assertEquals(SKILLED,claim.targetAgentId());
            int inputs=scope.taskId().equals(task)?2:0;
            assertEquals(inputs,claim.references().size());
            if (index==0) for(String[] other:List.of(new String[]{"0",CLIENT},new String[]{TENANT,"other"})) {
                var wrong=new AgentTaskBountyBootstrapClaimDTO(claim.bootstrapId(),other[0],other[1],claim.ownerJiacn(),task,
                        claim.sourceBusinessActionId(),claim.requirementRevision(),claim.requirementAnchor(),claim.assignmentRevision(),
                        claim.targetAgentId(),claim.grantId(),claim.grantVersion(),claim.permittedOperation(),claim.references(),
                        claim.referenceSummarySha256(),claim.leaseOwner(),claim.leaseUntil(),claim.claimAttempt(),claim.outboxVersion());
                assertThrows(IllegalArgumentException.class,()->discussionEntry.prepare(wrong));
                assertThrows(IllegalArgumentException.class,()->discussionEntry.admit(wrong));
            }
            discussionEntry.prepare(claim);
            tx.executeWithoutResult(status->{assertFalse(discussionEntry.admit(claim).replay());status.setRollbackOnly();});
            assertDiscussionCount(index);
            var result=discussionEntry.admit(claim);
            assertFalse(result.replay());assertNull(result.stepId());
            var replay=discussionEntry.admit(claim);
            assertTrue(replay.replay());assertEquals(result.conversationId(),replay.conversationId());
            assertEquals(result.requestId(),replay.requestId());assertEquals(result.userMessageId(),replay.userMessageId());
            assertDiscussionCount(index+1);
            assertEquals(inputs,db.queryForObject("""
                    SELECT JSON_LENGTH(source_catalog_json) FROM chat_typed_admission
                    WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=? AND conversation_id=? AND request_id=?
                    """,Integer.class,TENANT,CLIENT,OWNER,task,result.conversationId(),result.requestId()));
            var reconciled=bootstrap.reconcile(scope.owner(),new AgentTaskBountyBootstrapReconcileDTO(claim.bootstrapId(),claim.outboxVersion(),
                    claim.leaseOwner(),claim.claimAttempt(),AgentTaskBountyBootstrapReconcileDTO.Outcome.ADMITTED,
                    result.conversationId(),result.requestId(),null),System.currentTimeMillis());
            assertEquals("ADMITTED",reconciled.status());
            var view=client.call("/agent/tasks/"+task+"/point-and-deliberate/request",keys.get(task),null,OWNER,PAYER,200,"E0");
            assertEquals("ADMITTED",view.path("bootstrapState").asText());assertEquals(claim.grantId(),view.path("grantId").asText());
            assertEquals(result.conversationId(),view.path("conversationId").asText());
            assertEquals(result.requestId(),view.path("initialRequestId").asText());
        }
        assertTrue(remaining.isEmpty());assertTrue(bootstrap.isRecoveryIdle());
        var dispatches=discussionOutbox.discover(System.currentTimeMillis(),10);
        assertEquals(2,dispatches.size());
        var expected=new java.util.HashSet<>(grants.values());
        for(var row:dispatches) {
            assertTrue(expected.remove(row.getTaskGrantId()));assertEquals(OWNER,row.getOwnerJiacn());
            assertEquals(provider(SKILLED),discussionAuthority.outgoing(row).executorOwner());
            String id=row.getDispatchId();
            var bound=discussionAuthority.incoming(TENANT,CLIENT,provider(SKILLED),SKILLED,id);
            assertEquals(row.getTaskGrantId(),bound.dispatch().getTaskGrantId());
            for(String other:List.of(OWNER,"owner-a"))
                assertThrows(ChatDeliberationException.class,()->discussionAuthority.incoming(TENANT,CLIENT,other,SKILLED,id));
        }
        assertEquals(1989,balance("test-wallet"));assertInstallationSettled();
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        System.out.println("POINT_DISCUSSION admitted=2 rollback=2 replay=2 sources=2,0 dispatched=0");
    }
    private void assertDiscussionCount(int expected) {assertDiscussionCount(expected,0);}
    private void assertDiscussionCount(int expected,int completed) {
        for(String table:List.of("chat_message","chat_dispatch_outbox"))
            assertEquals(expected+completed,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        for(String table:List.of("chat_bounty_binding","chat_conversation","chat_request","chat_turn",
                "chat_context_snapshot","chat_typed_admission","chat_typed_review_context"))
            assertEquals(expected,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cyf.capabilityEsPort",matches="[0-9]+")
    void residentIndexedOrdinaryConfirmedScope() throws Exception {
        resident=true;indexed=true;confirmedScopeRepricing();
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cyf.capabilityEsPort",matches="[0-9]+")
    void indexedOrdinaryPricedTeam() throws Exception {
        indexed=true;
        var offers=pricedTeamOffers(new AgentTaskMetaDaoImpl());
        var draft=recommendedPreview();
        var manual=new HashMap<>(preview());
        for (String field:List.of("taskVersion","requirementRevision")) {
            draft.put(field,offers.team().get(field));
            manual.put(field,offers.team().get(field));
        }
        String quote="@"+taskPath()+"/quotes",picker="@"+taskPath()+"/assignee-candidates?pageSize=50";
        var rows=(List<Map<String,Object>>)request(picker,"",null,OWNER,PAYER,200).get("items");
        var ids=rows.stream().map(row->(String)row.get("agentId")).sorted().toList();
        assertEquals(List.of("agt_"+"a".repeat(32),SKILLED),ids);
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",ids);
        var before=offerCounts();

        // The provider opts out between reading the list and asking for a price. Keep the index intact.
        policy(SKILLED,false,1);
        var remaining=(List<Map<String,Object>>)request(picker,"",null,OWNER,PAYER,200).get("items");
        assertEquals(List.of(ids.getFirst()),remaining.stream().map(row->row.get("agentId")).toList());
        assertEquals(1L,search.documentCount());
        assertOrdinaryRecommendation(remaining,"1");
        request(quote,"race-during-opt-out",intent,OWNER,PAYER,404);
        var old=offers.single();
        assertEquals(old,((List<?>)request(quote,"after-baseline",intent,OWNER,PAYER,200).get("quotes")).getLast());
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)old.get("quoteId"),(String)old.get("recommendationId"));
        var denied=assertThrows(AgentTaskExecutionGrantException.class,()->assignments.assignForDeliberation(
                scope.owner(),scope.taskId(),"closed-single-01",SKILLED,1,2,payment));
        assertEquals(AgentTaskExecutionGrantException.Reason.CONFLICT,denied.reason());
        rejectPriorTeam(offers.team(),draft,"confirm-while-closed");
        for (var input:List.of(draft,manual)) {
            var refused=request("/previews","closed-preview-"+input.get("mode"),input,OWNER,PAYER,200);
            assertEquals(false,refused.get("available"));
            assertEquals(List.of("NOT_ELIGIBLE"),refused.get("reasons"));
        }
        assertEquals(before,offerCounts());

        // Same task and installations, different policy revision. Only a fresh preview may sign.
        policy(SKILLED,true,2);
        assertIndexedRecommendation(true,"1");
        rejectPriorTeam(offers.team(),draft,"confirm-after-reopen");
        assertEquals(false,request("/previews","closed-preview-RECOMMENDED",draft,OWNER,PAYER,200).get("available"));
        assertEquals(old,((List<?>)request(quote,"after-baseline",intent,OWNER,PAYER,200).get("quotes")).getLast());
        assertEquals(before,offerCounts());
        var renewed=request(quote,"reopened-new-batch",intent,OWNER,PAYER,200);
        var current=assertScopedPrice(renewed);
        for (String field:List.of("quoteId","recommendationId")) assertNotEquals(old.get(field),current.get(field));
        assertEquals(renewed,request(quote,"reopened-new-batch",intent,OWNER,PAYER,200));
        var team=confirmation("reopened-new-preview",draft);
        for (String field:List.of("planId","quoteId")) assertNotEquals(offers.team().get(field),team.get(field));
        assertUnsigned();
        finishPricedTeam(team);
    }
    private List<Integer> offerCounts() {
        return List.of("economy_task_quote_batch","economy_task_quote","agent_team_plan").stream()
                .map(table->db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class)).toList();
    }
    private void rejectPriorTeam(Map<String,Object> offer,Map<String,Object> draft,String key) throws Exception {
        request("/operations/request","recommend-after-scope",null,OWNER,PAYER,409);
        request("/previews","recommend-after-scope",draft,OWNER,PAYER,409);
        request("/confirmations",key,offer,OWNER,PAYER,409);
        assertEquals("1",db.queryForObject("SELECT task_version FROM agent_task_meta WHERE task_id=?",String.class,scope.taskId()));
        assertUnsigned();
        for (String table:List.of("economy_task_charge","agent_task_work_item","economy_transaction"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
    }
    private record ConfirmedPrice(Map<String,Object> command,Map<String,Object> saved,Map<String,Object> result) {
        Map<?,?> single() { return (Map<?,?>)((List<?>)result.get("quotes")).getLast(); }
    }
    private ConfirmedPrice confirmAndPrice() throws Exception {
        var tx=new org.springframework.transaction.support.TransactionTemplate(transactions);
        if (resident) search.awaitScheduledIndex(managed!=null);
        if(indexed)assertIndexedRecommendation(managed!=null,"0");
        else pricing.install(tx,provider(SKILLED),SKILLED);
        String path="@"+taskPath(),edit=path+"/requirements/edit",quote=path+"/quotes",key="confirm-scope";
        var ids=List.of("agt_"+"a".repeat(32),SKILLED);
        var initial=Map.<String,Object>of("expectedTaskVersion","0","agentIds",ids);
        var old=request(quote,"before-confirm",initial,OWNER,PAYER,200);
        if (managed!=null) {
            verifyHallSelection(scope.taskId(),"0","before-confirm",old,true);
            for (var entry:(List<?>)old.get("quotes")) {
                var row=(Map<?,?>)entry;
                assertEquals("FIXED_FALLBACK",((Map<?,?>)row.get("estimateSummary")).get("method"));
                assertEquals("1",((Map<?,?>)row.get("amount")).get("amountMinor"));
            }
        }
        request(edit,"",null,"other","user-other",404);
        var current=request(edit+"?includeScopeOptions=true","",null,OWNER,PAYER,200);
        assertEquals("0",current.get("taskVersion"));assertEquals("1",current.get("requirementRevision"));
        var option=(Map<?,?>)((List<?>)current.get("scopeOptions")).getFirst();
        assertEquals("notice.check",option.get("capabilityId"));
        var attached=(List<?>)current.get("attachments");assertEquals(2,attached.size());
        var refs=sources().stream().map(m->m.fileId()+"@1").sorted().toList();
        var item=Map.of("itemId","w0","capabilityId",option.get("capabilityId"),"capabilityVersion",option.get("capabilityVersion"),
                "parameters",Map.of(),"deliverables",Map.of(),"inputRefs",refs,"dependsOn",List.of());
        var confirmation=Map.of("schemaVersion","CONFIRMED_SCOPE_V1","workItems",List.of(item),"acceptanceText","列出通知变更");
        if (drafts!=null) {
            assertEquals("读书会通知核对",current.get("description"));
            assertEquals(sources().stream().map(m->Map.of("fileId",m.fileId(),"version",1)).collect(java.util.stream.Collectors.toSet()),
                    new HashSet<>(attached));
        }
        String description=Objects.toString(current.get("description"),"");
        var command=new HashMap<String,Object>(Map.of("title",current.get("title"),"description",description,"expectedTaskVersion","0",
                "expectedRequirementRevision","1","attachments",attached,"scopeConfirmation",confirmation));
        request(edit,key,command,"other","user-other",404);
        request(edit,"",command,OWNER,PAYER,400);
        // Detach one material, then reference it in the same save. The failed confirmation must undo the detach.
        command.put("attachments",List.of(attached.getFirst()));
        request(edit,key,command,OWNER,PAYER,400);
        assertEquals(attached,request(edit,"",null,OWNER,PAYER,200).get("attachments"));
        request(edit,key,null,OWNER,PAYER,404);
        command.put("attachments",attached);
        var saved=request(edit,key,command,OWNER,PAYER,200);
        assertEquals("1",saved.get("taskVersion"));assertEquals("2",saved.get("requirementRevision"));
        assertEquals(description,saved.get("description"));assertEquals(confirmation,saved.get("confirmedScope"));
        assertEquals(saved,request(edit,key,null,OWNER,PAYER,200));
        assertEquals(saved,request(edit,key,command,OWNER,PAYER,200));
        request(edit,"stale-edit",command,OWNER,PAYER,409);
        command.put("title","改标题");request(edit,key,command,OWNER,PAYER,409);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_task_requirement_edit_operation",Integer.class));
        request(path+"/recommend","",Map.of("expectedTaskVersion","0"),OWNER,PAYER,409);
        request(quote,"stale-quote",initial,OWNER,PAYER,409);
        assertEquals(old,request(quote,"before-confirm",initial,OWNER,PAYER,200));
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",ids);
        if(indexed) {
            if (resident) search.awaitScheduledIndex(true);
            else {
                search.repairSkill(TENANT,CLIENT,SKILLED,publicSkills,false);
                search.refresh();
            }
            assertIndexedRecommendation(true,"1");
        }
        var fixed=request(quote,"before-baseline",intent,OWNER,PAYER,200);
        var fixedRow=(Map<?,?>)((List<?>)fixed.get("quotes")).getLast();
        assertEquals("FIXED_FALLBACK",((Map<?,?>)fixedRow.get("estimateSummary")).get("method"));
        pricing.publishBaseline(tx,"pair",new java.math.BigDecimal("0.21"));
        var result=request(quote,"after-baseline",intent,OWNER,PAYER,200);
        assertScopedPrice(result);
        assertEquals(fixed,request(quote,"before-baseline",intent,OWNER,PAYER,200));
        return new ConfirmedPrice(command,saved,result);
    }
    private Map<?,?> assertScopedPrice(Map<String,Object> result) {
        return assertScopedPrice(result,scope.taskId(),7);
    }
    private Map<?,?> assertScopedPrice(Map<String,Object> result,String taskId,int wen) {
        var rows=(List<?>)result.get("quotes");assertEquals(2,rows.size());
        var unavailable=(Map<?,?>)rows.getFirst();var priced=(Map<?,?>)rows.getLast();
        assertEquals("UNAVAILABLE",unavailable.get("state"));assertEquals("CAPABILITY_MISMATCH",unavailable.get("unavailableReason"));
        assertNull(unavailable.get("quoteId"));assertNull(unavailable.get("amount"));
        assertPublishedPrice(priced,SKILLED,taskId,wen);
        return priced;
    }
    private void assertPublishedPrice(Map<?,?> priced,String agent,String taskId,int wen) {
        assertEquals("AVAILABLE",priced.get("state"));assertEquals(agent,priced.get("agentId"));
        assertEquals(Integer.toString(wen),((Map<?,?>)priced.get("amount")).get("amountMinor"));
        var summary=(Map<?,?>)priced.get("estimateSummary");assertEquals("GROUP_MEAN",summary.get("method"));
        assertEquals(3,summary.get("sampleCount"));assertEquals("PUBLISHED",summary.get("qualityStatus"));
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM economy_task_quote WHERE quote_id=? AND tenant_id=? AND client_id=?
                AND owner_jiacn=? AND task_id=? AND payer_user_id=? AND amount_wen=?
                """,Integer.class,priced.get("quoteId"),TENANT,CLIENT,OWNER,taskId,PAYER,wen));
    }
    private void disablePricedSkill() {
        assertEquals(1,db.update("""
                UPDATE agent_skill_managed_state SET desired_enabled=FALSE,skill_revision=skill_revision+1
                WHERE tenant_id=? AND client_id=? AND agent_id=? AND active_installation_id=? AND desired_enabled=TRUE
                """,TENANT,CLIENT,SKILLED,"si_"+SKILLED));
    }
    @Test void ordinaryOrderReopenedExternalAgentRequiresFreshSingleQuote() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        var price=confirmAndPrice();
        var old=price.single();
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",List.of("agt_"+"a".repeat(32),SKILLED));
        String path="@"+taskPath()+"/quotes";
        var original=new AgentTaskExecutionGrantService.Payment(PAYER,(String)old.get("quoteId"),(String)old.get("recommendationId"));
        policy(SKILLED,false,1);
        var closed=assertThrows(AgentTaskExecutionGrantException.ExternalServiceClosed.class,()->assignments.assignForDeliberation(
                scope.owner(),scope.taskId(),"old-single-closed",SKILLED,1,2,original));
        assertEquals(AgentTaskExecutionGrantException.Reason.CONFLICT,closed.reason());
        assertUnsigned();
        policy(SKILLED,true,2);
        assertEquals(price.result(),request(path,"after-baseline",intent,OWNER,PAYER,200));
        var denied=assertThrows(AgentTaskExecutionGrantException.class,()->assignments.assignForDeliberation(
                scope.owner(),scope.taskId(),"old-single-reopened",SKILLED,1,2,original));
        assertEquals(AgentTaskExecutionGrantException.Reason.TASK_QUOTE_UNAVAILABLE,denied.reason());
        assertUnsigned();
        for(String table:List.of("economy_task_charge","economy_transaction","agent_task_bounty_bootstrap_outbox"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        var current=assertScopedPrice(request(path,"fresh-single-reopened",intent,OWNER,PAYER,200));
        assertNotEquals(old.get("quoteId"),current.get("quoteId"));
        assertEquals(old.get("amount"),current.get("amount"));
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)current.get("quoteId"),(String)current.get("recommendationId"));
        java.util.function.Supplier<String> sign=()->assignments.assignForDeliberation(scope.owner(),scope.taskId(),
                "new-single-reopened",SKILLED,1,2,payment).getGrantId();
        var grant=sign.get();assertNotNull(grant);
        policy(SKILLED,false,3);
        assertEquals(grant,sign.get());assertEquals(1993,balance("test-wallet"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
    }
    @Test void ordinaryOrderSignedPriceSurvivesCostWithdrawalAndCommittedGrantReplaysAfterDisable() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        var row=confirmAndPrice().single();
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)row.get("quoteId"),(String)row.get("recommendationId"));
        pricing.verifyCompositeThenWithdrawPricing(new org.springframework.transaction.support.TransactionTemplate(transactions),
                provider(SKILLED),SKILLED,binding(SKILLED));
        assertUnsigned();
        java.util.function.Supplier<String> sign=()->assignments.assignForDeliberation(scope.owner(),scope.taskId(),
                "signed-original-01",SKILLED,1,2,payment).getGrantId();
        var grant=sign.get(); assertNotNull(grant); assertEquals(1993,balance("test-wallet"));
        disablePricedSkill();
        assertEquals(grant,sign.get()); assertEquals(1993,balance("test-wallet"));
        for(String table:List.of("economy_task_charge","economy_transaction","economy_escrow","agent_task_execution_grant","agent_task_bounty_bootstrap_outbox"))
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE quote_id=? AND amount_wen=7 AND state='HELD'",
                Integer.class,payment.quoteId()));
    }
    private void confirmedScopeRepricing() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        var price=confirmAndPrice();
        var command=price.command();var result=price.result();
        var ids=List.of("agt_"+"a".repeat(32),SKILLED);
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",ids);
        String edit="@"+taskPath()+"/requirements/edit",quote="@"+taskPath()+"/quotes";
        // Keep both the old search document and the reported profile. Neither can substitute for live authorization.
        disablePricedSkill();
        if(indexed) {
            assertEquals(1L,search.documentCount());
            assertOrdinaryRecommendation(ids.stream().map(id->Map.of("agentId",id)).toList(),"1");
        }
        var revoked=request(quote,"after-disable",intent,OWNER,PAYER,200);
        var disabled=(Map<?,?>)((List<?>)revoked.get("quotes")).getLast();
        assertEquals(SKILLED,disabled.get("agentId"));assertEquals("UNAVAILABLE",disabled.get("state"));
        assertEquals("CAPABILITY_MISMATCH",disabled.get("unavailableReason"));
        assertNull(disabled.get("amount"));assertNull(disabled.get("quoteId"));
        assertEquals(result,request(quote,"after-baseline",intent,OWNER,PAYER,200));
        // A historical receipt is not admission. Neither the stale index nor the reported
        // cost profile may keep a disabled installation eligible for the first reservation.
        var row=price.single();
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)row.get("quoteId"),(String)row.get("recommendationId"));
        var denied=assertThrows(AgentTaskExecutionGrantException.class,()->assignments.assignForDeliberation(
                scope.owner(),scope.taskId(),"disabled-single-01",SKILLED,1,2,payment));
        assertEquals(AgentTaskExecutionGrantException.Reason.TASK_QUOTE_UNAVAILABLE,denied.reason());
        assertUnsigned();
        for (String table:List.of("economy_task_charge","economy_task_cost_sample","agent_task_bounty_bootstrap_outbox"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        command.remove("scopeConfirmation");command.put("expectedTaskVersion","1");command.put("expectedRequirementRevision","2");
        var changed=request(edit,"revise-scope",command,OWNER,PAYER,200);
        assertEquals("2",changed.get("taskVersion"));assertNull(changed.get("confirmedScope"));
        request(edit,"confirm-scope",null,OWNER,PAYER,409);
        request(quote,"old-intent",intent,OWNER,PAYER,409);
        assertEquals(result,request(quote,"after-baseline",intent,OWNER,PAYER,200));
        var revised=request(quote,"revised",Map.of("expectedTaskVersion","2","agentIds",ids),OWNER,PAYER,200);
        var reset=(Map<?,?>)((List<?>)revised.get("quotes")).getLast();
        assertEquals("FIXED_FALLBACK",((Map<?,?>)reset.get("estimateSummary")).get("method"));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge",Integer.class));
        assertUnsigned();
    }
    private record Offers(Map<?,?> single,Map<String,Object> team) {}
    private Offers pricedTeamOffers(AgentTaskMetaDaoImpl meta) throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a",meta);startHttp();
        String key="before-edit-preview";
        var unsigned=manualConfirmation(key);
        assertEquals(unsigned.get("quoteId"),request("/operations/request",key,null,OWNER,PAYER,200).get("quoteId"));
        var price=confirmAndPrice();
        var saved=price.saved();
        // Neither the original preview nor the new single-agent price commits team work.
        request("/operations/request",key,null,OWNER,PAYER,409);
        request("/previews",key,preview(),OWNER,PAYER,409);
        request("/confirmations","confirm-before-edit",unsigned,OWNER,PAYER,409);
        request("/previews","preview-outdated",recommendedPreview(),OWNER,PAYER,409);
        assertUnsigned();
        var options=request("/options","",null,OWNER,PAYER,200);
        assertEquals(false,options.get("activePlan"));
        assertEquals(2,((List<?>)options.get("files")).size());
        var draft=recommendedPreview();
        for (String field:List.of("taskVersion","requirementRevision")) {
            assertEquals(saved.get(field),options.get(field));
            draft.put(field,options.get(field));
        }
        var offer=confirmation("recommend-after-scope",draft);
        assertEquals(saved.get("taskVersion"),offer.get("taskVersion"));
        assertEquals(saved.get("requirementRevision"),offer.get("requirementRevision"));
        assertNotEquals(unsigned.get("planId"),offer.get("planId"));
        assertNotEquals(price.single().get("quoteId"),offer.get("quoteId"));
        assertUnsigned();
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge",Integer.class));
        return new Offers(price.single(),offer);
    }
    private void finishPricedTeam(Map<String,Object> offer) throws Exception {
        confirmOnce(offer);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge",Integer.class));
        var reserve=db.queryForObject("""
                SELECT reserve_transaction_id FROM economy_task_charge
                WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=? AND payer_user_id=?
                  AND quote_id=? AND amount_wen=160 AND state='HELD' AND terminal_transaction_id IS NULL
                """,String.class,TENANT,CLIENT,OWNER,scope.taskId(),PAYER,offer.get("quoteId"));
        assertNotNull(reserve);
        assertEquals(offer.get("requirementRevision"),request("/options","",null,OWNER,PAYER,200).get("requirementRevision"));
        finishSignedOrder();
        checkFunds("CAPTURED");
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge",Integer.class));
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM economy_task_charge c JOIN economy_team_terminal t
                  ON t.tenant_id=c.tenant_id AND t.client_id=c.client_id AND t.reserve_id=c.reserve_transaction_id
                WHERE c.tenant_id=? AND c.client_id=? AND c.owner_jiacn=? AND c.task_id=? AND c.payer_user_id=?
                  AND c.quote_id=? AND c.reserve_transaction_id=? AND c.amount_wen=160
                  AND c.state='CAPTURED' AND c.terminal_transaction_id IS NOT NULL AND t.outcome='CAPTURED'
                """,Integer.class,TENANT,CLIENT,OWNER,scope.taskId(),PAYER,offer.get("quoteId"),reserve));
    }
    // Only add a denial to the private rent projection. Do not change the live channel, offer or policy.
    private void expiredRent(String tenant,String client,String x) {
        String agent="agt_"+x.repeat(32);
        assertEquals(1,db.update("""
                INSERT INTO economy_hosting_lease(lease_id,principal_type,principal_id,persona_code,agent_id,binding_id,
                  plan_id,plan_version,amount_wen,period_seconds,status,paid_from,paid_through,latest_intent_id,
                  version,tenant_id,client_id,create_time,update_time)
                VALUES (?,'USER',?,?,?,?,'agent-self-hosted',1,50,60,'ACTIVE',1,60001,?,1,?,?,1,1)
                ""","expired-"+x,"user-"+provider(agent),"persona-"+x,agent,Long.toString(binding(agent)),"intent-"+x,tenant,client));
    }
    private void assertSingleQuoteAfterExpiry(String version,boolean scoped) throws Exception {
        String path="@"+taskPath()+"/quotes";
        String other="agt_"+"a".repeat(32);
        var intent=Map.<String,Object>of("expectedTaskVersion",version,"agentIds",List.of(other,SKILLED));
        var old=request(path,"prior-single",intent,OWNER,PAYER,200);
        var price=(Map<?,?>)((List<?>)old.get("quotes")).getLast();
        assertEquals(scoped?"7":"1",((Map<?,?>)price.get("amount")).get("amountMinor"));
        expiredRent(TENANT,CLIENT,"b");
        expiredRent("other-tenant",CLIENT,"a");
        var before=offerCounts();
        leaseReads.set(0);
        assertEquals(old,request(path,"prior-single",intent,OWNER,PAYER,200));
        assertEquals(0,leaseReads.get());
        var freshQuote=request(path,"new-single",intent,OWNER,PAYER,200);
        var rows=(List<?>)freshQuote.get("quotes");
        assertEquals(2,rows.size());
        var denied=(Map<?,?>)rows.getLast();
        assertEquals(SKILLED,denied.get("agentId"));
        assertEquals("UNAVAILABLE",denied.get("state"));
        assertEquals("CANDIDATE_UNAVAILABLE",denied.get("unavailableReason"));
        for(String field:List.of("amount","quoteId","estimateSummary"))assertNull(denied.get(field));
        var peer=(Map<?,?>)rows.getFirst();
        assertEquals(other,peer.get("agentId"));
        assertEquals(denied.get("recommendationId"),peer.get("recommendationId"));
        if(scoped)assertEquals("CAPABILITY_MISMATCH",peer.get("unavailableReason"));
        else assertEquals("1",((Map<?,?>)peer.get("amount")).get("amountMinor"));
        assertEquals(1,leaseReads.get());
        assertEquals(freshQuote,request(path,"new-single",intent,OWNER,PAYER,200));
        assertEquals(1,leaseReads.get());
        assertEquals(List.of(before.get(0)+1,before.get(1)+(scoped?0:1),before.get(2)),offerCounts());
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)price.get("quoteId"),(String)price.get("recommendationId"));
        var rejected=assertThrows(cn.jia.agent.hosting.HostingRentApplicationException.class,()->assignments.assignForDeliberation(
                scope.owner(),scope.taskId(),"expired-single-assign",SKILLED,Long.parseLong(version),scoped?2:1,payment));
        assertEquals(409,rejected.status());
        assertUnsigned();
    }
    @Test void ordinaryOrderExpiredRentCannotIssueSingleFallback() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp();
        assertSingleQuoteAfterExpiry("0",false);
    }
    @Test void ordinaryOrderExpiredRentCannotIssueSingleGroupPrice() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp();
        confirmAndPrice();
        assertSingleQuoteAfterExpiry("1",true);
    }
    @Test void ordinaryOrderExpiredRentCannotProvideLastRequiredSlot() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp();
        var old=manualConfirmation(PREVIEW);
        expiredRent(TENANT,CLIENT,"a");
        rejectStale(old,"expired-rent-confirm");
        for(var draft:List.of(preview(),recommendedPreview())) {
            var result=request("/previews","expired-rent-"+draft.get("mode"),draft,OWNER,PAYER,200);
            assertEquals(false,result.get("available"));
            assertEquals(List.of("NOT_ELIGIBLE"),result.get("reasons"));
            assertEquals(List.of(),result.get("candidates"));
            assertFalse(result.containsKey("quoteId"));
        }
        request("/operations/request",PREVIEW,null,OWNER,PAYER,409);
        request("/previews",PREVIEW,preview(),OWNER,PAYER,409);
        for (String table:List.of("agent_team_plan","economy_task_quote"))
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        assertUnsigned();
    }
    @Test void ordinaryOrderExpiredRentExcludedBeforeAutomaticTeamRanking() throws Exception {
        fresh=true;notice=true;competingTeams=true;setup("owner-b","owner-a");startHttp();
        var draft=recommendedPreview();
        var prior=confirmation("rent-before-expiry-001",draft);
        assertEquals(preview().get("preferences"),prior.get("assignments"));
        expiredRent(TENANT,CLIENT,"a");
        expiredRent("other-tenant",CLIENT,"b");
        expiredRent(TENANT,"other-client","d");
        leaseReads.set(0);
        var result=request("/previews",PREVIEW,draft,OWNER,PAYER,200);
        var offer=confirmationFields(result);
        assertEquals(1,leaseReads.get(),"one rent observation for four providers");
        assertEquals(List.of("Agent-b","Agent-c","Agent-d"),((List<Map<String,Object>>)result.get("candidates"))
                .stream().map(row->(String)row.get("name")).sorted().toList());
        assertEquals(List.of(Map.of("slot","base","agentId","agt_"+"b".repeat(32)),
                Map.of("slot","change","agentId","agt_"+"d".repeat(32))),offer.get("assignments"));
        assertNotEquals(prior.get("quoteId"),offer.get("quoteId"));
        assertEquals(result,request("/operations/request",PREVIEW,null,OWNER,PAYER,200));
        assertUnsigned();
        confirmOnce(offer);
        expiredRent(TENANT,CLIENT,"d"); // Already signed: do not break delivery authorization or a buyer's refund.
        cancelOnly=true;finishSignedOrder();
        assertEquals(0,balance("earn-agt_"+"d".repeat(32)));
    }
    private Map<String,Object> refreshedSingleAfterOptOut() throws Exception {
        var entries=(List<Map<String,Object>>)request("@"+taskPath()+"/assignee-candidates?pageSize=50","",null,OWNER,PAYER,200).get("items");
        var ids=entries.stream().map(row->(String)row.get("agentId")).sorted().toList();
        assertEquals(List.of(SKILLED,"agt_"+"c".repeat(32),"agt_"+"d".repeat(32)),ids);
        var prices=request("@"+taskPath()+"/quotes","updated-list",Map.of("expectedTaskVersion","1","agentIds",ids),OWNER,PAYER,200);
        var rows=(List<Map<String,Object>>)prices.get("quotes");
        assertEquals(ids,rows.stream().map(row->(String)row.get("agentId")).toList());
        assertEquals("7",((Map<?,?>)rows.getFirst().get("amount")).get("amountMinor"));
        for(var row:rows.subList(1,3)) assertEquals("CAPABILITY_MISMATCH",row.get("unavailableReason"));
        assertEquals("GROUP_MEAN",((Map<?,?>)rows.getFirst().get("estimateSummary")).get("method"));
        return rows.getFirst();
    }
    @Test void ordinaryOrderBatchReadsBothProvidersAndRejectsSameIdReconnectUntilRedeclaration() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        var online=Map.of(SKILLED,"online",SECOND_AGENT,"online");
        var lost=Map.of(SKILLED,"online",SECOND_AGENT,"unavailable");
        runtimeReads.set(0);installationReads.set(0);
        assertRankedAvailability(online);
        assertEquals(List.of(2,2),List.of(runtimeReads.get(),installationReads.get()),"one batch per observation");
        var proof=auth.currentRegisteredProof(TENANT,CLIENT,SECOND_AGENT);
        auth.disconnect("channel-a");
        assertRankedAvailability(lost);
        var next=auth.bind("channel-a",proof,()->true);
        assertRankedAvailability(lost);
        runtimeReads.set(0);installationReads.set(0);
        var page=request("@"+taskPath()+"/assignee-candidates?pageSize=50","",null,OWNER,PAYER,200);
        assertEquals(List.of(1,1),List.of(runtimeReads.get(),installationReads.get()),"picker uses the same batch");
        var rows=(List<Map<String,Object>>)page.get("items");
        assertEquals(2,rows.size());
        for(var row:rows) assertEquals(lost.get(row.get("agentId")),row.get("availability"));
        // Even a valid new receipt cannot preserve a declaration replaced during the final check.
        var reads=new AtomicInteger();
        ready.registerObserved("channel-a",TENANT,worker,CLIENT,SECOND_AGENT,discussionDeclaration(),
                ()->{throw new AssertionError("unexpected per-session read");},o->{
                    if (!(o instanceof AgentRuntimeAuthenticationService.RecommendationChannel observed)
                            || !observed.issued(next) || !observed.matches("channel-a",TENANT,CLIENT,worker,SECOND_AGENT,next.runtimeInstanceId())) return false;
                    if(reads.incrementAndGet()==2) registerDiscussion("channel-a",SECOND_AGENT,worker,next);
                    return true;
                },()->{throw new AssertionError("unexpected assignment check");});
        assertRankedAvailability(lost);
        assertEquals(2,reads.get());
        assertRankedAvailability(online);
        single.verifyReads().run();
        assertUnsigned();
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_quote",Integer.class));
    }
    @Test void ordinaryOrderCrossPageQuoteReadsEachInstallationOncePerPhase() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        confirmAndPrice();
        // Cross the 128-target authority batch as well as the picker and recommendation page sizes.
        for(int i=1;i<=127;i++) addOfflineIdentity("agt_%032x".formatted(i),OWNER,100+i,"offline-"+i);
        var ids=new ArrayList<String>();
        String cursor="";
        for(int count:List.of(50,50,29)) {
            var page=request("@"+taskPath()+"/assignee-candidates?pageSize=50"+(cursor.isEmpty()?"":"&afterAgentId="+cursor),"",null,OWNER,PAYER,200);
            var items=(List<?>)page.get("items");assertEquals(count,items.size());
            for(var entry:items)ids.add((String)((Map<?,?>)entry).get("agentId"));
            cursor=(String)page.get("nextAfterAgentId");
            assertEquals(count==50?ids.getLast():null,cursor);
        }
        assertEquals(129,ids.size());assertEquals(129,new HashSet<>(ids).size());assertEquals(SKILLED,ids.getLast());
        var intent=Map.<String,Object>of("expectedTaskVersion","1","agentIds",ids);
        String path="@"+taskPath()+"/quotes",key="cross-page-quote";
        quoteAuthorizationReads.set(0);
        var result=request(path,key,intent,OWNER,PAYER,200);
        // Two registered agents, once each in preparation and again under the issue locks.
        assertEquals(4,quoteAuthorizationReads.get());
        var rows=(List<?>)result.get("quotes");assertEquals(ids.size(),rows.size());
        var price=(Map<?,?>)rows.getLast();assertPublishedPrice(price,SKILLED,scope.taskId(),7);
        for(int i=0;i<ids.size()-1;i++) {
            var row=(Map<?,?>)rows.get(i);
            assertEquals(ids.get(i),row.get("agentId"));assertEquals(price.get("recommendationId"),row.get("recommendationId"));
            assertEquals("CAPABILITY_MISMATCH",row.get("unavailableReason"));assertNull(row.get("quoteId"));assertNull(row.get("amount"));
        }
        disablePricedSkill();
        assertEquals(result,request(path,key,intent,OWNER,PAYER,200));assertEquals(4,quoteAuthorizationReads.get());
        var updated=request(path,"cross-page-new",intent,OWNER,PAYER,200);
        assertEquals(8,quoteAuthorizationReads.get());
        var withdrawn=(Map<?,?>)((List<?>)updated.get("quotes")).getLast();
        assertEquals("CAPABILITY_MISMATCH",withdrawn.get("unavailableReason"));assertNull(withdrawn.get("quoteId"));
        assertUnsigned();
    }
    @Test void ordinaryOrderFinalPageWithdrawalInvalidatesFirstPageRecommendation() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        // The two live external agents straddle the cursor at positions 100 and 101.
        var expected=new HashMap<String,String>();
        for(int i=1;i<=99;i++) {
            String id="agt_%032x".formatted(i);
            addOfflineIdentity(id,OWNER,100+i,"offline-"+i);
            expected.put(id,"unavailable");
        }
        expected.put(SECOND_AGENT,"unavailable");
        expected.put(SKILLED,"online");
        var pages=new AtomicInteger();
        afterCandidatePage=()->{
            if(pages.incrementAndGet()==4) ready.remove("channel-a"); // page two of the final observation
        };
        assertRankedAvailability(expected,Set.of(SECOND_AGENT,SKILLED));
        assertEquals(4,pages.get());
        single.verifyReads().run();
        assertUnsigned();
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_quote",Integer.class));
    }
    @Test void ordinaryOrderRankingUsesFinalReadinessWithoutLosingEitherExternalCandidate() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        String channel="channel-b";
        var proof=auth.currentRegisteredProof(TENANT,CLIENT,SKILLED);
        var reads=new AtomicInteger();
        ready.register(channel,TENANT,lead,CLIENT,SKILLED,discussionDeclaration(),()->{
            boolean current=auth.isCurrentBinding(channel,TENANT,CLIENT,lead,SKILLED,proof.scope().runtimeInstanceId());
            assertTrue(current);
            if (reads.incrementAndGet()==2) ready.remove(channel);
            return current;
        });
        assertRankedAvailability(Map.of(SKILLED,"unavailable",SECOND_AGENT,"online"));
        assertEquals(2,reads.get());
        registerDiscussion(channel,SKILLED,lead,auth.bind(channel,proof,()->true));
        assertRankedAvailability(Map.of(SKILLED,"online",SECOND_AGENT,"online"));
        single.verifyReads().run();
        assertUnsigned();
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_quote",Integer.class));
    }
    private void assertRankedAvailability(Map<String,String> expected) throws Exception {
        assertRankedAvailability(expected,expected.keySet());
    }
    private void assertRankedAvailability(Map<String,String> expected,Set<String> externalIds) throws Exception {
        var view=request("@"+taskPath()+"/recommend","",Map.of("expectedTaskVersion","0"),OWNER,PAYER,200);
        assertEquals("NO_MATCH",view.get("state"));
        assertEquals(true,view.get("candidateSetComplete"));
        var actual=new HashMap<String,String>();
        for (var row:(List<Map<String,Object>>)view.get("recommendations")) {
            var agent=(Map<?,?>)row.get("agent");
            String id=(String)agent.get("agentId");
            assertNull(actual.put(id,(String)agent.get("status")));
            assertEquals(!externalIds.contains(id),agent.get("boundToMe"));
            assertEquals(List.of(),row.get("evidence"));
        }
        assertEquals(expected,actual);
    }
    @Test void ordinarySingleDisconnectAfterHoldRollsBackAndReconnectRequiresFreshDeclaration() throws Exception {
        String channel="channel-b";
        var holds=new AtomicInteger();
        afterSingleHold=()->{if(holds.incrementAndGet()==1) auth.disconnect(channel);};
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        var price=confirmAndPrice().single();
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)price.get("quoteId"),(String)price.get("recommendationId"));
        var proof=auth.currentRegisteredProof(TENANT,CLIENT,SKILLED);
        java.util.function.Function<String,String> sign=key->assignments.assignForDeliberation(
                scope.owner(),scope.taskId(),key,SKILLED,1,2,payment).getGrantId();
        java.util.function.Consumer<String> rejected=key->{
            var denied=assertThrows(AgentTaskExecutionGrantException.class,()->sign.apply(key));
            assertEquals(AgentTaskExecutionGrantException.Reason.TASK_DELIBERATION_NOT_READY,denied.reason());
            assertEquals(1,holds.get());
            assertUnsigned();
            for(String table:List.of("economy_task_charge","economy_transaction","agent_task_bounty_bootstrap_outbox",
                    "agent_task_work_item","agent_task_member"))
                assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        };
        rejected.accept("lost-after-hold");
        var next=auth.bind(channel,proof,()->true);
        rejected.accept("reused-channel");
        registerDiscussion(channel,SKILLED,lead,next);
        String grant=sign.apply("explicit-retry");
        assertNotNull(grant);
        auth.disconnect(channel);
        assertEquals(grant,sign.apply("explicit-retry"));
        assertEquals(2,holds.get());
        assertEquals(1993,balance("test-wallet"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE quote_id=? AND amount_wen=7 AND state='HELD'",
                Integer.class,payment.quoteId()));
    }
    @Test void ordinaryOrderWithdrawalDuringReadBlocksStaleSingleUntilReregistered() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp(false);
        var price=confirmAndPrice().single();
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)price.get("quoteId"),(String)price.get("recommendationId"));
        var proof=auth.currentRegisteredProof(TENANT,CLIENT,SKILLED);
        String channel="channel-b";
        Runnable withdrawDuringRead=()->ready.register(channel,TENANT,lead,CLIENT,SKILLED,discussionDeclaration(),()->{
            boolean current=auth.isCurrentBinding(channel,TENANT,CLIENT,lead,SKILLED,proof.scope().runtimeInstanceId());
            assertTrue(current);
            ready.remove(channel);
            return current;
        });
        withdrawDuringRead.run();
        var page=request("@"+taskPath()+"/assignee-candidates?pageSize=50","",null,OWNER,PAYER,200);
        var rows=(List<Map<String,Object>>)page.get("items");
        assertEquals(2,rows.size());
        assertEquals(Set.of(SKILLED,SECOND_AGENT),rows.stream().map(row->row.get("agentId")).collect(java.util.stream.Collectors.toSet()));
        for (var row:rows) assertEquals(SKILLED.equals(row.get("agentId"))?"unavailable":"online",row.get("availability"));
        withdrawDuringRead.run();
        var denied=assertThrows(AgentTaskExecutionGrantException.class,()->assignments.assignForDeliberation(
                scope.owner(),scope.taskId(),"withdrawn-single",SKILLED,1,2,payment));
        assertEquals(AgentTaskExecutionGrantException.Reason.TASK_DELIBERATION_NOT_READY,denied.reason());
        assertUnsigned();
        for (String table:List.of("economy_task_charge","economy_transaction","agent_task_bounty_bootstrap_outbox"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        registerDiscussion(channel,SKILLED,lead,auth.bind(channel,proof,()->true));
        java.util.function.Supplier<String> sign=()->assignments.assignForDeliberation(scope.owner(),scope.taskId(),
                "confirmed-single",SKILLED,1,2,payment).getGrantId();
        String grant=sign.get();assertNotNull(grant);assertEquals(grant,sign.get());
        assertEquals(1993,balance("test-wallet"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE quote_id=? AND amount_wen=7 AND state='HELD'",
                Integer.class,payment.quoteId()));
    }
    @Test void ordinaryOrderNoTeamRouteStillAllowsExplicitSingleAfterPeerOptOut() throws Exception {
        fresh=true;notice=true;competingTeams=true;setup("owner-b","owner-a");startHttp(false);
        var price=confirmAndPrice();
        policy("agt_"+"a".repeat(32),false,1);
        var current=refreshedSingleAfterOptOut();
        assertNotEquals(price.single().get("quoteId"),current.get("quoteId"));
        supply("b",true,0,409);
        var draft=recommendedPreview();
        for(String field:List.of("taskVersion","requirementRevision")) draft.put(field,price.saved().get(field));
        var unavailable=request("/previews",PREVIEW,draft,OWNER,PAYER,200);
        assertEquals(false,unavailable.get("available"));
        assertEquals(List.of("NOT_ELIGIBLE"),unavailable.get("reasons"));
        assertFalse(unavailable.containsKey("quoteId"));
        assertUnsigned();
        for(String table:List.of("agent_team_capability","economy_team_offer","economy_task_charge","economy_transaction"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);

        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)current.get("quoteId"),(String)current.get("recommendationId"));
        java.util.function.Supplier<String> sign=()->assignments.assignForDeliberation(scope.owner(),scope.taskId(),
                "explicit-single",SKILLED,1,2,payment).getGrantId();
        var grant=sign.get();assertNotNull(grant);assertEquals(grant,sign.get());
        assertEquals(1993,balance("test-wallet"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge WHERE quote_id=? AND amount_wen=7 AND state='HELD'",
                Integer.class,payment.quoteId()));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_team_run",Integer.class));
    }
    @Test void ordinaryOrderOptOutRecommendsAnotherProviderAndPaysOnlySignedTeam() throws Exception {
        competingTeams=true;
        var offers=pricedTeamOffers(new AgentTaskMetaDaoImpl());
        assertEquals(preview().get("preferences"),offers.team().get("assignments"));
        var draft=recommendedPreview();
        for(String field:List.of("taskVersion","requirementRevision")) draft.put(field,offers.team().get(field));
        String former="agt_"+"a".repeat(32), other="agt_"+"c".repeat(32), replacement="agt_"+"d".repeat(32);
        policy(former,false,1);
        rejectPriorTeam(offers.team(),draft,"confirm-former-team");
        refreshedSingleAfterOptOut();

        // A single-agent mismatch need not disqualify a provider from an approved team role.
        var result=request("/previews",PREVIEW,draft,OWNER,PAYER,200);
        var offer=confirmationFields(result);
        assertEquals(List.of(Map.of("slot","base","agentId",SKILLED),
                Map.of("slot","change","agentId",replacement)),offer.get("assignments"));
        assertNotEquals(offers.team().get("quoteId"),offer.get("quoteId"));
        assertEquals(result,request("/operations/request",PREVIEW,null,OWNER,PAYER,200));
        assertUnsigned();
        expectedWorkerAgent=replacement;
        finishPricedTeam(offer);
        assertEquals("owner-d",db.queryForObject("SELECT executor_owner_jiacn FROM agent_team_target WHERE plan_id=? AND slot='change' AND agent_id=?",
                String.class,offer.get("planId"),replacement));
        for(String id:List.of(former,other)) assertEquals(0,balance("earn-"+id));
    }
    @Test void ordinaryOrderTiedTeamsPublishOnlyTheSelectedQuoteAndSettleOnce() throws Exception {
        fresh=true;notice=true;competingTeams=true;setup("owner-b","owner-a");startHttp();
        var picker=request("@"+taskPath()+"/assignee-candidates?pageSize=50","",null,OWNER,PAYER,200);
        var entries=(List<Map<String,Object>>)picker.get("items");
        assertEquals(4,entries.size());
        assertIndependentQuotes(entries);
        var draft=recommendedPreview();
        capabilityReads.set(0); runtimeReads.set(0); installationReads.set(0);
        var result=request("/previews",PREVIEW,draft,OWNER,PAYER,200);
        var offer=confirmationFields(result);
        assertEquals(List.of(1,1,1),List.of(capabilityReads.get(),runtimeReads.get(),installationReads.get()),
                "automatic preview: capabilities, runtime rows, installations");
        assertEquals(List.of("Agent-a","Agent-b","Agent-c","Agent-d"),((List<Map<String,Object>>)result.get("candidates"))
                .stream().map(row->(String)row.get("name")).sorted().toList());
        // A and D have identical quality, queue depth and price for the change slot.
        // C is cheaper but belongs to a lower quality band.
        assertEquals(4,((List<?>)result.get("candidates")).size());
        assertEquals(preview().get("preferences"),offer.get("assignments"));
        assertEquals(result,request("/operations/request",PREVIEW,null,OWNER,PAYER,200));
        assertEquals(result,request("/previews",PREVIEW,draft,OWNER,PAYER,200));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_team_plan",Integer.class));
        assertEquals(entries.size()+1,db.queryForObject("SELECT COUNT(*) FROM economy_task_quote",Integer.class));
        assertUnsigned();
        finishPricedTeam(offer);
        for (String x:List.of("c","d")) assertEquals(0,balance("earn-agt_"+x.repeat(32)));
    }
    @Test void ordinaryOrderThirdPageExternalTeamSurvivesLookupAndSettlesOnce() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp();
        // Eligible for the owner picker, not for execution. No simulated session, offer or team permission.
        var offline=new ArrayList<String>();
        for (int i=0;i<128;i++) {
            String id="agt_%032x".formatted(i+1);
            addOfflineIdentity(id,OWNER,100+i,"offline-"+i);
            offline.add(id);
        }
        String picker="@"+taskPath()+"/assignee-candidates?pageSize=50";
        var actual=new ArrayList<String>();
        String cursor="";
        for (int count:List.of(50,50,30)) {
            var page=request(picker+(cursor.isEmpty()?"":"&afterAgentId="+cursor),"",null,OWNER,PAYER,200);
            var items=(List<?>)page.get("items");
            assertEquals(count,items.size());
            for (var item:items) actual.add((String)((Map<?,?>)item).get("agentId"));
            cursor=(String)page.get("nextAfterAgentId");
            assertEquals(count==50?actual.getLast():null,cursor);
        }
        assertEquals(offline,actual.subList(0,128));
        assertEquals(List.of("agt_"+"a".repeat(32),"agt_"+"b".repeat(32)),actual.subList(128,130));
        var draft=recommendedPreview();
        var limited=request("/previews","first-page-only-001",draft,OWNER,PAYER,200);
        assertEquals(List.of("TEAM_LIMIT"),limited.get("reasons"));
        assertUnsigned();
        services.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "three-page-fixture",Map.of("cyf.team.search-budget","130")));
        var result=request("/previews",PREVIEW,draft,OWNER,PAYER,200);
        var offer=confirmationFields(result);
        assertEquals(preview().get("preferences"),offer.get("assignments"));
        assertEquals(2,((List<?>)result.get("candidates")).size());
        assertEquals(result,request("/operations/request",PREVIEW,null,OWNER,PAYER,200));
        assertEquals(result,request("/previews",PREVIEW,draft,OWNER,PAYER,200));
        assertUnsigned();
        finishPricedTeam(offer);
    }
    @Test void ordinaryOrderReverseRolesBothCommitOnce() throws Exception { reverseRoles(false); }
    @Test void ordinaryOrderReverseRolesFirstRollbackLeavesSecondIntact() throws Exception { reverseRoles(true); }
    private void reverseRoles(boolean rollback) throws Exception {
        fresh=true; notice=true; reversePair=true;
        setup("owner-b","owner-a"); startHttp();
        supply("a",true,0,200,"-other","base");
        supply("b",true,0,200,"-other","change");
        String a="agt_"+"a".repeat(32), b="agt_"+"b".repeat(32);
        var reversed=new HashMap<>(preview());
        reversed.put("preferences",List.of(Map.of("slot","base","agentId",a),Map.of("slot","change","agentId",b)));
        var first=manualConfirmation(PREVIEW);
        var second=confirmationFields(request("@/agent/tasks/"+otherOrder.taskId()+"/team/previews","preview-request-002",reversed,OWNER,PAYER,200));
        assertEquals(preview().get("preferences"),first.get("assignments"));
        assertEquals(reversed.get("preferences"),second.get("assignments"));
        for(String field:List.of("planId","quoteId")) assertNotEquals(first.get(field),second.get(field));
        assertUnsigned();

        var leader=Thread.currentThread();
        var firstLocks=new ArrayList<String>(); var secondLocks=new ArrayList<String>();
        var competing=new CountDownLatch(1);
        String otherKey="confirm-request-002";
        var contender=new FutureTask<>(()->tasks.post(otherOrder,PAYER,"CONFIRM",otherKey,null,second));
        try(var pool=Executors.newSingleThreadExecutor()) {
            doAnswer(call->{
                boolean leading=Thread.currentThread()==leader;
                var order=leading?firstLocks:secondLocks;
                order.add(call.getArgument(3,String.class));
                if (!leading) competing.countDown();
                var target=call.callRealMethod();
                // Start the other transaction while holding the first identity lock, before taking the second.
                if (leading && order.size()==1) {
                    pool.execute(contender);
                    assertTrue(competing.await(10,TimeUnit.SECONDS));
                }
                return target;
            }).when(signingAuthority).lockForAssignment(eq(TENANT),eq(CLIENT),eq(OWNER),anyString());
            var receipt=new org.springframework.transaction.support.TransactionTemplate(transactions).execute(tx->{
                var signed=tasks.post(scope,PAYER,"CONFIRM",CONFIRM,null,first);
                assertFalse(contender.isDone());
                assertEquals(1840,balance("test-wallet"));
                if (rollback) tx.setRollbackOnly();
                return signed;
            });
            var otherReceipt=contender.get(15,TimeUnit.SECONDS);
            assertEquals(List.of(a,b),firstLocks); assertEquals(firstLocks,secondLocks);
            assertReverseOrder(otherOrder,otherKey,second,otherReceipt,a);
            if (!rollback) assertReverseOrder(scope,CONFIRM,first,receipt,b);
        }
        if (rollback) {
            assertNull(store.run(scope));
            assertEquals(0,db.queryForObject("SELECT task_version FROM agent_task_meta WHERE task_id=?",Integer.class,scope.taskId()));
            for(String table:List.of("agent_task_member","agent_task_work_item","agent_task_execution_grant","economy_task_charge"))
                assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE task_id=?",Integer.class,scope.taskId()),table);
        }
        int signed=rollback?1:2;
        assertEquals(2000-160*signed,balance("test-wallet"));
        for(String table:List.of("economy_task_charge","economy_transaction","economy_escrow","economy_team_allocation","agent_task_execution_grant","agent_team_run"))
            assertEquals(signed,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        assertEquals(signed,db.queryForObject("SELECT COUNT(*) FROM agent_team_operation WHERE action_name='CONFIRM'",Integer.class));
    }
    private void assertReverseOrder(TeamScope order,String key,Map<String,Object> offer,Map<String,Object> receipt,String leadId) {
        assertEquals(receipt,operations.lookup(order,PAYER,"CONFIRM",key));
        assertEquals(receipt,tasks.post(order,PAYER,"CONFIRM",key,null,offer));
        var run=store.run(order);
        assertEquals(offer.get("planId"),run.planId());
        String id=order.taskId();
        assertEquals(leadId,db.queryForObject("SELECT assigned_agent_id FROM agent_task_meta WHERE task_id=? AND task_version=1",String.class,id));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_task_member WHERE task_id=? AND member_status='accepted'",Integer.class,id));
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM agent_task_work_item WHERE task_id=? AND work_type='team_plan_1'",Integer.class,id));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_task_execution_grant WHERE task_id=? AND state='ACTIVE'",Integer.class,id));
        assertEquals(run.reserveTransactionId(),db.queryForObject("SELECT reserve_transaction_id FROM economy_task_charge WHERE task_id=? AND quote_id=? AND amount_wen=160 AND state='HELD'",String.class,id,offer.get("quoteId")));
    }
    @Test void ordinaryOrderExpiredPreviewRequiresFreshQuoteButKeepsSignedReceipt() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp();
        services.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "short-preview",Map.of("cyf.team.quote-seconds","3")));
        var draft=recommendedPreview();
        var first=request("/previews",PREVIEW,draft,OWNER,PAYER,200);
        var old=confirmationFields(first);
        awaitQuoteExpiry(first);
        request("/operations/request",PREVIEW,null,OWNER,PAYER,409);
        request("/previews",PREVIEW,draft,OWNER,PAYER,409);
        rejectStale(old,"expired-confirm-01");
        assertUnsigned();
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_task_charge",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));

        var next=request("/previews","renewed-preview-01",draft,OWNER,PAYER,200);
        var current=confirmationFields(next);
        assertNotEquals(old.get("quoteId"),current.get("quoteId"));
        var signed=request("/confirmations",CONFIRM,current,OWNER,PAYER,200);
        awaitQuoteExpiry(next);
        assertEquals(signed,operations.lookup(scope,PAYER,"CONFIRM",CONFIRM));
        assertEquals(signed,request("/confirmations",CONFIRM,current,OWNER,PAYER,200));
        assertEquals(1840,balance("test-wallet"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM economy_transaction",Integer.class));
        assertEquals(current.get("quoteId"),db.queryForObject("SELECT quote_id FROM economy_task_charge WHERE state='HELD'",String.class));
    }
    private static void awaitQuoteExpiry(Map<String,Object> preview) throws InterruptedException {
        long expires=Long.parseLong((String)preview.get("expiresAtMs"));
        long issued=Long.parseLong((String)preview.get("serverTimeMs"));
        assertTrue(issued<expires && expires-issued<=3000);
        TimeUnit.MILLISECONDS.sleep(expires-System.currentTimeMillis()+1);
        assertTrue(System.currentTimeMillis()>=expires);
    }
    private <T> T holdRootUntilContender(AgentTaskMetaDaoImpl meta,java.util.function.Supplier<T> first,int expectedBalance,
                                         ExecutorService pool,FutureTask<?> contender,boolean rollback) {
        var waiting=new CountDownLatch(1);
        var leader=Thread.currentThread();
        doAnswer(call->{
            if(Thread.currentThread()!=leader) waiting.countDown();
            return call.callRealMethod();
        }).when(meta).findByTaskIdForUpdateInOwnerScope(TENANT,CLIENT,OWNER,scope.taskId());
        return new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status->{
            var receipt=first.get();
            assertNotNull(receipt);
            assertEquals(expectedBalance,balance("test-wallet"));
            pool.execute(contender);
            // Do not commit until the competing transaction has reached the real SELECT FOR UPDATE.
            assertDoesNotThrow(()->{assertTrue(waiting.await(10,TimeUnit.SECONDS));});
            assertFalse(contender.isDone());
            if(rollback) status.setRollbackOnly();
            return receipt;
        });
    }
    private Map<String,Object> mandateBody(int ceiling,List<String> allowed,long durationMs) {
        var body=new HashMap<>(preview()); body.remove("mode"); body.remove("preferences"); body.remove("template");
        body.put("templateIds",List.of(template())); body.put("maxTotalWen",String.valueOf(ceiling));
        body.put("leadId","agt_"+"b".repeat(32)); body.put("feeRevision","fee1"); body.put("maxMembers",2);
        body.put("expiresAtMs",String.valueOf(System.currentTimeMillis()+durationMs));
        body.put("allowedCandidates",allowed.stream().map(x->Map.of("template",template(),"slot",slot(x),"agentId","agt_"+x.repeat(32))).toList());
        return body;
    }
    private Map<String,Object> authorizeMandate(String key,Map<String,Object> body) throws Exception {
        var preview=request("/mandate-previews","mandate-preview-"+key,body,OWNER,PAYER,200);
        var consent=new HashMap<>(body); consent.put("scopeDigest",preview.get("scopeDigest"));
        var receipt=request("/mandates","mandate-consent-"+key,consent,OWNER,PAYER,200);
        assertEquals("ACTIVE",receipt.get("status")); assertUnsigned();
        return receipt;
    }
    private String authorizePair(int ceiling) throws Exception {
        return (String)authorizeMandate(String.valueOf(ceiling),mandateBody(ceiling,List.of("b","a"),600000)).get("mandateId");
    }
    private void assertNoRecruitment() {
        assertUnsigned();
        for(String table:List.of("economy_task_charge","economy_transaction","economy_task_quote","agent_team_plan","agent_task_work_item","agent_team_attempt"))
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
    }
    private void assertInactiveMandate(String id,String status,String key,Map<String,Object> body) {
        String previewKey="mandate-preview-"+key;
        assertAll(
            ()->assertFalse(tasks.options(scope,PAYER).containsKey("activeMandateId")),
            ()->assertEquals(status,tasks.mandate(scope,PAYER,id).get("status")),
            ()->assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->operations.lookup(scope,PAYER,"MANDATE_PREVIEW",previewKey)).code()),
            ()->assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(scope,PAYER,"MANDATE_PREVIEW",previewKey,"",body)).code()),
            ()->assertEquals("MANDATE_STALE",assertThrows(TeamFailure.class,()->mandates.recruit(scope,id,1)).code()),
            this::assertNoRecruitment);
    }
    @Test void mandateTextEditInvalidatesRecruitmentWithoutChangingMaterials() throws Exception {
        fresh=true;notice=true;setup("owner-b","owner-a");startHttp();
        var body=mandateBody(160,List.of("b","a"),600000);
        var receipt=authorizeMandate("original",body);
        String id=(String)receipt.get("mandateId"),edit="@"+taskPath()+"/requirements/edit";
        var hint=recovery.due(TENANT,CLIENT,TeamWakeups.Kind.RECRUIT,1).getFirst();
        assertEquals(id,request("/options","",null,OWNER,PAYER,200).get("activeMandateId"));
        var original=operations.lookup(scope,PAYER,"MANDATE_PREVIEW","mandate-preview-original");
        assertEquals(original,request("/mandate-previews","mandate-preview-original",body,OWNER,PAYER,200));
        assertFalse(original.containsKey("taskVersion") || original.containsKey("requirementRevision"));
        var current=request(edit,"",null,OWNER,PAYER,200);
        var saved=request(edit,"revise-notice-text",Map.of("title",current.get("title"),"description","请逐项列出时间和地点的变化",
                "expectedTaskVersion","0","expectedRequirementRevision","1","attachments",current.get("attachments")),OWNER,PAYER,200);
        assertEquals("1",saved.get("taskVersion"));assertEquals("2",saved.get("requirementRevision"));
        assertEquals(current.get("attachments"),request(edit,"",null,OWNER,PAYER,200).get("attachments"));
        assertInactiveMandate(id,"SUPERSEDED","original",body);
        assertEquals(receipt,operations.lookup(scope,PAYER,"MANDATE","mandate-consent-original"));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(hint));
        assertEquals("2",tasks.mandate(scope,PAYER,id).get("mandateVersion"));
        var revised=new HashMap<>(body); revised.put("taskVersion","1"); revised.put("requirementRevision","2");
        var next=authorizeMandate("revised",revised);
        assertNotEquals(id,next.get("mandateId"));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(hint));
        assertEquals(next.get("mandateId"),request("/options","",null,OWNER,PAYER,200).get("activeMandateId"));
        assertNoRecruitment();
    }
    @Test void mandateDeadlineInvalidatesPreviewWithoutConsumingConsent() throws Exception {
        fresh=true;setup("owner-b","owner-a");startHttp();
        var body=mandateBody(160,List.of("b","a"),3000);
        var receipt=authorizeMandate("deadline",body);
        String id=(String)receipt.get("mandateId");
        var hint=recovery.due(TENANT,CLIENT,TeamWakeups.Kind.RECRUIT,1).getFirst();
        awaitQuoteExpiry(receipt);
        assertInactiveMandate(id,"EXPIRED","deadline",body);
        assertEquals(TeamWakeups.Outcome.EXPIRED,recovery.process(hint));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(hint));
        assertEquals(receipt,operations.lookup(scope,PAYER,"MANDATE","mandate-consent-deadline"));
        assertEquals("2",tasks.mandate(scope,PAYER,id).get("mandateVersion"));
        assertNoRecruitment();
    }
    @Test void mandateRejectsBudgetScopeAndBindingLossOnFreshOrder() throws Exception {
        fresh=true; setup("owner-b","owner-a"); startHttp();
        String a="agt_"+"a".repeat(32),b="agt_"+"b".repeat(32);
        var leadActor=new TeamState.Executor(TENANT,CLIENT,lead,b,binding(b));
        var over=authorizePair(159);
        var proposal=new TeamPorts.Recruitment.Proposal(over,1,template(),Map.of("copy",b,"story",a));
        assertEquals("BUDGET_EXCEEDED",assertThrows(TeamFailure.class,()->mandates.propose(scope,leadActor,proposal)).code());
        var id=authorizePair(160);
        assertEquals("SUPERSEDED",request("/mandates/"+over,"",null,OWNER,PAYER,200).get("status"));
        assertEquals("MANDATE_STALE",assertThrows(TeamFailure.class,()->mandates.propose(scope,leadActor,proposal)).code());
        var expanded=new TeamPorts.Recruitment.Proposal(id,1,template(),Map.of("copy",b,"story",a,"faq","agt_"+"c".repeat(32)));
        assertEquals("MANDATE_STALE",assertThrows(TeamFailure.class,()->mandates.propose(scope,leadActor,expanded)).code());
        detach(a);
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->mandates.recruit(scope,id,1)).code());
        assertNoRecruitment();
    }
    @Test void mandateCompetingProposalsCommitOnlyFirstRoster() throws Exception { raceProposals(false); }
    @Test void mandateCompetingProposalsRollbackLeavesOtherRosterFreeToSign() throws Exception { raceProposals(true); }
    private void raceProposals(boolean rollback) throws Exception {
        fresh=true;notice=true;competingTeams=true;
        var meta=spy(new AgentTaskMetaDaoImpl()); setup("owner-b","owner-a",meta); startHttp();
        var consent=authorizeMandate("proposals",mandateBody(160,List.of("b","a","d"),600000));
        String id=(String)consent.get("mandateId"),b="agt_"+"b".repeat(32),a="agt_"+"a".repeat(32),d="agt_"+"d".repeat(32);
        var actor=new TeamState.Executor(TENANT,CLIENT,lead,b,binding(b));
        var first=new TeamPorts.Recruitment.Proposal(id,1,template(),Map.of("base",b,"change",a));
        var second=new TeamPorts.Recruitment.Proposal(id,1,template(),Map.of("base",b,"change",d));
        var winner=raceSigning(meta,()->mandates.propose(scope,actor,first),()->mandates.propose(scope,actor,second),rollback,"KEY_REUSED");
        assertEquals(winner,mandates.propose(scope,actor,rollback?second:first));
        assertEquals("KEY_REUSED",assertThrows(TeamFailure.class,()->mandates.propose(scope,actor,rollback?first:second)).code());
        assertEquals(rollback?d:a,db.queryForObject("SELECT agent_id FROM agent_team_target WHERE plan_id=? AND slot='change'",String.class,winner.get("planId")));
        assertOneTeamSigning(id,winner,true,1);
        cancelOnly=rollback;
        finishSignedOrder("DELEGATED");
        for(String x:List.of("c","d")) assertEquals(0,balance("earn-agt_"+x.repeat(32)));
    }
    @Test void mandateDirectConfirmationCommitsBeforeRecruitment() throws Exception { raceDirect(true,false); }
    @Test void mandateRecruitmentCommitsBeforeDirectConfirmation() throws Exception { raceDirect(false,false); }
    @Test void mandateDirectConfirmationRollsBackBeforeRecruitment() throws Exception { raceDirect(true,true); }
    @Test void mandateRecruitmentRollsBackBeforeDirectConfirmation() throws Exception { raceDirect(false,true); }
    private void raceDirect(boolean directFirst,boolean rollback) throws Exception {
        fresh=true;
        var meta=spy(new AgentTaskMetaDaoImpl()); setup("owner-b","owner-a",meta); startHttp();
        var offer=confirmation("direct-preview-001",recommendedPreview());
        String id=authorizePair(160);
        java.util.function.Supplier<Map<String,Object>> direct=()->tasks.post(scope,PAYER,"CONFIRM",CONFIRM,"",offer);
        java.util.function.Supplier<Map<String,Object>> recruit=()->mandates.recruit(scope,id,1);
        boolean delegated=directFirst==rollback;
        var winner=raceSigning(meta,directFirst?direct:recruit,directFirst?recruit:direct,rollback,directFirst?"MANDATE_STALE":"PLAN_STALE");
        assertEquals(winner,(delegated?recruit:direct).get());
        assertEquals(delegated?"PLAN_STALE":"MANDATE_STALE",assertThrows(TeamFailure.class,(delegated?direct:recruit)::get).code());
        if(delegated) assertNotEquals(offer.get("planId"),winner.get("planId"));
        else assertEquals(winner,operations.lookup(scope,PAYER,"CONFIRM",CONFIRM));
        // The direct preview is durable even when recruitment wins. Only the signed plan gets funds.
        assertOneTeamSigning(id,winner,delegated,delegated?2:1);
    }
    private Map<String,Object> raceSigning(AgentTaskMetaDaoImpl meta,java.util.function.Supplier<Map<String,Object>> first,
            java.util.function.Supplier<Map<String,Object>> second,boolean rollback,String rejection) throws Exception {
        try(var pool=Executors.newSingleThreadExecutor()) {
            var contender=new FutureTask<Map<String,Object>>(second::get);
            var receipt=holdRootUntilContender(meta,first,1840,pool,contender,rollback);
            if(rollback) return contender.get(15,TimeUnit.SECONDS);
            var failure=assertThrows(ExecutionException.class,()->contender.get(15,TimeUnit.SECONDS)).getCause();
            assertEquals(rejection,assertInstanceOf(TeamFailure.class,failure).code());
            return receipt;
        }
    }
    private void assertOneTeamSigning(String id,Map<String,Object> winner,boolean delegated,int previews) throws Exception {
        var result=request("/mandates/"+id,"",null,OWNER,PAYER,200);
        assertEquals(delegated?"CONSUMED":"SUPERSEDED",result.get("status"));
        assertEquals("2",result.get("mandateVersion"));
        if(delegated) assertEquals(winner.get("operationId"),result.get("operationId"));
        assertEquals(winner.get("planId"),request("","",null,OWNER,PAYER,200).get("planId"));
        assertEquals(1840,balance("test-wallet"));
        for(String table:List.of("economy_task_charge","economy_transaction","economy_escrow","economy_team_allocation","agent_task_execution_grant","agent_team_run"))
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        for(String table:List.of("economy_task_quote","agent_team_plan"))
            assertEquals(previews,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM agent_task_work_item",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_team_operation WHERE action_name IN ('PROPOSE','CONFIRM')",Integer.class));
    }
    @Test void mandateRevocationCommitsBeforeRecruitment() throws Exception { raceMandate(true,false); }
    @Test void mandateRecruitmentCommitsBeforeRevocation() throws Exception { raceMandate(false,false); }
    @Test void mandateRevocationRollsBackBeforeRecruitment() throws Exception { raceMandate(true,true); }
    @Test void mandateRecruitmentRollsBackBeforeRevocation() throws Exception { raceMandate(false,true); }
    private void raceMandate(boolean revokeFirst,boolean rollback) throws Exception {
        fresh=true;
        var meta=spy(new AgentTaskMetaDaoImpl()); setup("owner-b","owner-a",meta); startHttp();
        String id=authorizePair(160),key="mandate-revoke-001";
        var version=Map.<String,Object>of("mandateVersion","1");
        java.util.function.Supplier<Map<String,Object>> recruit=()->mandates.recruit(scope,id,1);
        java.util.function.Supplier<Map<String,Object>> revoke=()->tasks.post(scope,PAYER,"REVOKE",key,id,version);
        boolean revoked=revokeFirst!=rollback;
        Map<String,Object> winner;
        try(var pool=Executors.newSingleThreadExecutor()) {
            var contender=new FutureTask<Map<String,Object>>((revokeFirst?recruit:revoke)::get);
            var receipt=holdRootUntilContender(meta,revokeFirst?revoke:recruit,revokeFirst?2000:1840,pool,contender,rollback);
            if(revokeFirst && !rollback) {
                var failure=assertThrows(ExecutionException.class,()->contender.get(15,TimeUnit.SECONDS)).getCause();
                assertEquals("MANDATE_STALE",assertInstanceOf(TeamFailure.class,failure).code());
                winner=receipt;
            } else {
                var second=contender.get(15,TimeUnit.SECONDS);
                if(!rollback) assertEquals(receipt.get("operationId"),second.get("operationId"));
                winner=rollback?second:receipt;
            }
        }
        var result=request("/mandates/"+id+"/revocations",key,version,OWNER,PAYER,200);
        assertEquals(revoked?"REVOKED":"CONSUMED",result.get("status"));
        assertEquals("2",result.get("mandateVersion")); assertEquals(winner.get("operationId"),result.get("operationId"));
        assertEquals(result,operations.lookup(scope,PAYER,"REVOKE",key));
        assertEquals(result.get("status"),request("/mandates/"+id,"",null,OWNER,PAYER,200).get("status"));
        if(revoked) {
            assertEquals("MANDATE_STALE",assertThrows(TeamFailure.class,recruit::get).code()); assertUnsigned();
        } else {
            assertEquals(winner,recruit.get()); assertEquals(winner.get("planId"),result.get("planId"));
            assertEquals(1840,balance("test-wallet"));
        }
        for(String table:List.of("economy_task_charge","economy_transaction","economy_escrow","economy_team_allocation",
                "economy_task_quote","agent_team_plan","agent_task_execution_grant","agent_team_run"))
            assertEquals(revoked?0:1,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        assertEquals(revoked?0:3,db.queryForObject("SELECT COUNT(*) FROM agent_task_work_item",Integer.class));
        assertEquals(revoked?0:1,db.queryForObject("SELECT COUNT(*) FROM agent_team_operation WHERE action_name='PROPOSE'",Integer.class));
        if(!revoked) {
            cancelOnly=rollback;
            finishSignedOrder("DELEGATED");
        }
    }
    @Test void ordinaryOrderSingleCommitsBeforeTeam() throws Exception { competeForOrder(false,false); }
    @Test void ordinaryOrderTeamCommitsBeforeSingle() throws Exception { competeForOrder(true,false); }
    @Test void ordinaryOrderTeamRollsBackBeforeSingle() throws Exception { competeForOrder(true,true); }
    @Test void ordinaryOrderSingleRollsBackBeforeTeam() throws Exception { competeForOrder(false,true); }

    private void competeForOrder(boolean teamFirst,boolean rollback) throws Exception {
        fresh=true;
        var meta=spy(new AgentTaskMetaDaoImpl());
        setup("owner-b","owner-a",meta);startHttp();
        var result=request("@"+taskPath()+"/quotes","competition-quote-01",
                Map.of("expectedTaskVersion","0","agentIds",List.of(SKILLED)),OWNER,PAYER,200);
        var row=(Map<?,?>)((List<?>)result.get("quotes")).getFirst();
        assertEquals("1",((Map<?,?>)row.get("amount")).get("amountMinor"));
        competeForOrder(meta,new Offers(row,confirmation("competition-preview-01",recommendedPreview())),1,teamFirst,rollback);
    }
    @Test void ordinaryOrderPricedSingleCommitsBeforeTeam() throws Exception { competeAfterPricing(false,false); }
    @Test void ordinaryOrderTeamCommitsBeforePricedSingle() throws Exception { competeAfterPricing(true,false); }
    @Test void ordinaryOrderTeamRollsBackBeforePricedSingle() throws Exception { competeAfterPricing(true,true); }
    @Test void ordinaryOrderPricedSingleRollsBackBeforeTeam() throws Exception { competeAfterPricing(false,true); }

    private void competeAfterPricing(boolean teamFirst,boolean rollback) throws Exception {
        var meta=spy(new AgentTaskMetaDaoImpl());
        var offers=pricedTeamOffers(meta);
        competeForOrder(meta,offers,7,teamFirst,rollback);
        // A rolled-back single admission must not leave a measurable sample on a team order.
        int samples=teamFirst!=rollback?0:1;
        assertEquals(samples,db.queryForObject("SELECT COUNT(*) FROM economy_task_cost_sample",Integer.class));
        assertEquals(samples,db.queryForObject("""
                SELECT COUNT(*) FROM economy_task_cost_sample WHERE tenant_id=? AND client_id=? AND owner_jiacn=?
                  AND task_id=? AND quote_id=? AND lifecycle_state='ACTIVE' AND sample_state='WAITING_EVIDENCE'
                """,Integer.class,TENANT,CLIENT,OWNER,scope.taskId(),offers.single().get("quoteId")));
    }
    private void competeForOrder(AgentTaskMetaDaoImpl meta,Offers offers,int singleWen,boolean teamFirst,boolean rollback) throws Exception {
        var offer=offers.team();var row=offers.single();
        long version=Long.parseLong((String)offer.get("taskVersion"));
        long revision=Long.parseLong((String)offer.get("requirementRevision"));
        var payment=new AgentTaskExecutionGrantService.Payment(PAYER,(String)row.get("quoteId"),(String)row.get("recommendationId"));
        assertUnsigned();
        // Run both admission services on the same root; no additional HTTP route is enabled.
        java.util.function.Supplier<String> singleSign=()->assignments.assignForDeliberation(scope.owner(),scope.taskId(),
                "competition-single-01",SKILLED,version,revision,payment).getGrantId();
        java.util.function.Supplier<String> teamSign=()->(String)tasks.post(scope,PAYER,"CONFIRM",CONFIRM,null,offer).get("operationId");
        var first=teamFirst?teamSign:singleSign;
        var second=teamFirst?singleSign:teamSign;
        try(var pool=Executors.newSingleThreadExecutor()) {
            var contender=new FutureTask<>(second::get);
            var receipt=holdRootUntilContender(meta,first,teamFirst?1840:2000-singleWen,pool,contender,rollback);
            if(rollback) {
                var committed=contender.get(15,TimeUnit.SECONDS);
                assertNotNull(committed);assertEquals(committed,second.get());
            } else {
                var failure=assertThrows(ExecutionException.class,()->contender.get(15,TimeUnit.SECONDS)).getCause();
                if(teamFirst) assertEquals(AgentTaskExecutionGrantException.Reason.BAD_REQUEST,
                        assertInstanceOf(AgentTaskExecutionGrantException.class,failure).reason());
                else assertEquals("PLAN_STALE",assertInstanceOf(TeamFailure.class,failure).code());
                assertEquals(receipt,first.get());
            }
        }
        boolean teamWon=teamFirst!=rollback;
        assertEquals(teamWon?1840:2000-singleWen,balance("test-wallet"));
        for(String table:List.of("economy_task_charge","economy_transaction","economy_escrow","agent_task_execution_grant"))
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class),table);
        assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM economy_task_charge WHERE tenant_id=? AND client_id=? AND owner_jiacn=?
                  AND task_id=? AND payer_user_id=? AND quote_id=? AND amount_wen=? AND state='HELD'
                """,Integer.class,TENANT,CLIENT,OWNER,scope.taskId(),PAYER,teamWon?offer.get("quoteId"):payment.quoteId(),teamWon?160:singleWen));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_task_execution_grant WHERE state='ACTIVE' AND executor_owner_jiacn='owner-b'",Integer.class));
        assertEquals(teamWon?2:1,db.queryForObject("SELECT COUNT(*) FROM agent_task_member",Integer.class));
        assertEquals(teamWon?1:0,db.queryForObject("SELECT COUNT(*) FROM agent_team_run",Integer.class));
        assertEquals(teamWon?1:0,db.queryForObject("SELECT COUNT(*) FROM economy_team_allocation",Integer.class));
        assertEquals(teamWon?0:1,db.queryForObject("SELECT COUNT(*) FROM agent_task_bounty_bootstrap_outbox",Integer.class));
    }
    @Test void ordinaryOrderOwnedTeam() throws Exception { fresh=true; exercise(OWNER,OWNER); }
    @Test void ordinaryOrderOwnedLead() throws Exception { fresh=true; exercise(OWNER,"owner-a"); }
    @Test void ordinaryOrderOwnedWorker() throws Exception { fresh=true; exercise("owner-b",OWNER); }
    @Test void ordinaryOrderSameProvider() throws Exception { fresh=true; exercise("owner-b","owner-b"); }
    @Test void ordinaryOrderExternalCancellation() throws Exception { fresh=true; cancelOnly=true; exercise(); }
    @Test void ordinaryOrderExternalRevision() throws Exception { fresh=true; revise=true; exercise(); }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cyf.capabilityEsPort",matches="[0-9]+")
    void indexedOrdinaryExternalTeam() throws Exception { indexed=true; fresh=true; notice=true; exercise(); }
    @Test void ordinaryOrderRecommendedExternalTeam() throws Exception { fresh=true; notice=true; exercise(); }
    @Test void resolveTentativeLocation()throws Exception{notice=true;exercise();}
    @Test void changedTimeMustPropagate()throws Exception{notice=true;time="16:10";exercise();}
}
