package cn.jia.agent.schedules;

import cn.jia.agent.schedules.ConversationProposals.*;
import cn.jia.chat.service.WorkspaceConversationAccessService;
import cn.jia.chat.service.WorkspaceConversationAccessService.ConversationView;
import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.*;
import cn.jia.agent.entity.HallItemRow;
import cn.jia.agent.event.AgentEventPublisher;
import cn.jia.agent.mapper.*;
import cn.jia.agent.service.*;
import cn.jia.common.dao.BaseDaoImpl;
import cn.jia.core.service.BaseServiceImpl;
import cn.jia.task.mapper.TaskItemMapper;
import cn.jia.task.mapper.TaskPlanMapper;
import cn.jia.task.service.TaskService;
import cn.jia.task.service.impl.TaskItemDaoImpl;
import cn.jia.task.service.impl.TaskPlanDaoImpl;
import cn.jia.task.service.impl.TaskServiceImpl;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import cn.jia.agent.service.impl.*;
import cn.jia.agent.config.*;
import cn.jia.agent.service.recommendation.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.lang.reflect.Field;
import cn.jia.agent.entity.AgentTaskDTO;
import cn.jia.agent.entity.AgentTaskExecutionGrantDTO;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.mapper.CommissionMapper;
import cn.jia.agent.mapper.ToolScheduleMapper;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.schedules.CommissionPlans.*;
import cn.jia.agent.service.*;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.recommendation.IndependentTaskQuotes;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.economy.common.Money;
import cn.jia.economy.config.*;
import cn.jia.economy.mapper.EconomyLedgerMapper;
import cn.jia.economy.mapper.EconomyTaskBillingMapper;
import cn.jia.economy.service.impl.EconomyPostingServiceImpl;
import cn.jia.economy.service.impl.TaskBillingServiceImpl;
import cn.jia.economy.task.TaskBillingService;
import cn.jia.economy.task.TaskQuoteBatches;
import cn.jia.task.scheduling.*;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Private MySQL, real plan, cursor, billing and posting. Agent creation/quote/grant boundaries are controlled doubles. */
class CommissionMySqlTest extends SkillManagementMySqlFixture {
    final Actor actor=new Actor("payer","0","client","owner");
    final OwnerScope owner=new OwnerScope("0","client","owner");
    final ScheduleService scheduler=mock(ScheduleService.class);
    final AgentTaskCreationOperationService creation=mock(AgentTaskCreationOperationService.class);
    final IndependentTaskQuotes quotes=mock(IndependentTaskQuotes.class);
    final AgentTaskExecutionGrantService grants=mock(AgentTaskExecutionGrantService.class);
    final Template template=new Template("阅读","提交摘要","agent",Map.of("kind","REQUEST"),"MANUAL");
    final Map<String,Object> rule=Map.of("mode","CALENDAR","start","2026-01-01T00:00","times",List.of("09:00"),"unit","DAYS","misfire","SKIP","zone","Asia/Shanghai");
    final Terms terms=new Terms("1","1","Asia/Shanghai","2099-12-31");
    final TaskBillingService.Binding binding=new TaskBillingService.Binding(1,"requirement","inputs","agent","batch", TaskBillingService.Binding.executorDigest("owner",1,null));
    JdbcTemplate db;
    ActionProposalMapper cardMapper;
    CommissionMapper rows;
    CommissionPlans plans;
    CommissionJob job;
    TransactionTemplate tx;
    TaskBillingService billing;
    String fault="";
    private TaskBillingService.Task task(String id){return new TaskBillingService.Task(actor.scope(),actor.ownerJiacn(),id);}
    private void failAt(String stage){if(fault.equals(stage))throw new IllegalStateException(stage);}
    @BeforeEach void setup() throws Exception {
        var name="sc"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE "+name+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var ds=source(name);db=new JdbcTemplate(ds);
        new EconomySchemaInitializer(db).afterPropertiesSet();
        new ResourceDatabasePopulator(new ClassPathResource("db/economy-task-quote-preparation-v1.sql"),
                new ClassPathResource("db/economy-task-quote-batch-v1.sql"),
                new ClassPathResource("db/economy-task-quote-features-v2.sql")).execute(ds);
        for(String file:List.of("agent-commission-run-v1","agent-commission-plan-v1"))
            new ResourceDatabasePopulator(new ClassPathResource("db/"+file+".sql")).execute(ds);
        db.execute("CREATE TABLE agent_task_meta(tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),task_id VARCHAR(100) PRIMARY KEY,reward_status VARCHAR(32))");
        db.update("INSERT INTO economy_account(account_id,owner_type,owner_id,purpose,currency,balance_wen,allow_negative,status,version,tenant_id,client_id,create_time,update_time) VALUES('wallet','USER','payer','AVAILABLE','WEN',1,0,'ACTIVE',0,'0','client',1,1)");
        db.execute("CREATE TABLE agent_identity_registry(id BIGINT,binding_id BIGINT,tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),canonical_agent_id VARCHAR(100),lifecycle_status VARCHAR(32),canonical_type VARCHAR(32))");
        db.execute("CREATE TABLE agent_identity_alias(registry_id BIGINT,tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),alias_value VARCHAR(100),canonical_agent_id VARCHAR(100),alias_type VARCHAR(40),alias_status VARCHAR(20),valid_from BIGINT, valid_to BIGINT,audit_reason VARCHAR(80))");
        db.execute("CREATE TABLE agent_persona_binding(id BIGINT,client_id VARCHAR(50),jiacn VARCHAR(50),tenant_id VARCHAR(50),status INT,bound_at BIGINT,persona_code VARCHAR(128),agent_id VARCHAR(100))");
        db.update("INSERT INTO agent_identity_registry VALUES(1,2,'0','client','owner','agent','ACTIVE','USER')");
        db.update("INSERT INTO agent_persona_binding VALUES(2,'client','owner','0',1,100,'role','agent')");
        new ResourceDatabasePopulator(new ClassPathResource("db/task-scheduled-work-v1.sql")).execute(ds);
        var config=new Configuration();config.setMapUnderscoreToCamelCase(true);
        config.addMapper(cn.jia.task.mapper.ScheduledWorkMapper.class);config.addMapper(ActionProposalMapper.class);config.addMapper(CommissionMapper.class);config.addMapper(EconomyLedgerMapper.class);config.addMapper(EconomyTaskBillingMapper.class);
        var factory=new SqlSessionFactoryBean();factory.setConfiguration(config);factory.setDataSource(ds);
        var session=new SqlSessionTemplate(factory.getObject());rows=session.getMapper(CommissionMapper.class);cardMapper=session.getMapper(ActionProposalMapper.class);
        var manager=new DataSourceTransactionManager(ds);tx=new TransactionTemplate(manager);tx.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        var ledger=session.getMapper(EconomyLedgerMapper.class);
        var gate=new EconomyPreviewGate(new EconomyPreviewProperties(true,List.of(new EconomyPreviewProperties.AllowedScope("0","client"))));
        billing=new TaskBillingServiceImpl(session.getMapper(EconomyTaskBillingMapper.class),ledger,
                new EconomyPostingServiceImpl(ledger,manager,gate),new tools.jackson.databind.ObjectMapper(),null);
        var policy=new FixedTenantAdmissionPolicy("0","client");
        queue=new ScheduledWorkStore(session.getMapper(cn.jia.task.mapper.ScheduledWorkMapper.class),policy,manager);
        plans=new CommissionPlans(rows,policy,scheduler);
        job=new CommissionJob(rows,plans,scheduler,policy,manager,creation,quotes,grants);
        when(creation.create(any(),anyString(),any())).thenAnswer(call->{
            var dto=new AgentTaskDTO();dto.setId(UUID.randomUUID().toString());dto.setTaskVersion("0");
            db.update("INSERT INTO agent_task_meta VALUES ('0','client','owner',?,'assigned')",dto.getId());failAt("create");
            return new AgentTaskCreationOperationService.Result(new AgentTaskCreationOperationService.Receipt(2,"op",dto.getId(),1,"COMMITTED",call.<AgentTaskCreationOperationService.CreateCommand>getArgument(2).inputRefs(),dto),false);
        });
        when(quotes.quote(eq(actor),anyString(),anyString(),any())).thenAnswer(call->{
            String id=call.getArgument(1);var q=billing.storeFixedFallback(task(id),binding,"payer",TaskQuoteBatches.Reason.OUT_OF_DISTRIBUTION);failAt("quote");
            return new TaskQuoteBatches.Result(id,"0",1,List.of(new TaskQuoteBatches.Item("agent",TaskQuoteBatches.State.AVAILABLE,q.quoteId(),"batch",Money.wen(q.amountWen()),null,
                    new TaskQuoteBatches.Summary("FIXED_FALLBACK","1",0,"FIXED_PRICE"))));
        });
        when(grants.assignForDeliberation(any(),anyString(),anyString(),eq("agent"),eq(0L),eq(1L),any())).thenAnswer(call->{
            String id=call.getArgument(1);AgentTaskExecutionGrantService.Payment pay=call.getArgument(6);
            try {billing.reserve(task(id),pay.quoteId(),binding,pay.payerUserId());}
            catch(cn.jia.economy.exception.EconomyPostingException e){
                if(e.reason()!=cn.jia.economy.exception.EconomyPostingException.Reason.INSUFFICIENT_FUNDS)throw e;
                throw new AgentTaskExecutionGrantException(AgentTaskExecutionGrantException.Reason.TASK_FUNDS_INSUFFICIENT,"insufficient");
            }
            failAt("reserve");return new AgentTaskExecutionGrantDTO().setTaskId(id).setTargetAgentId("agent");
        });
    }
    private <T>T write(Supplier<T> work){return tx.execute(status->work.get());}
    private Draft draft(String ref,String revision,String spendVersion){
        var raw=new Draft(1,template,rule,terms,null,null,revision,spendVersion,ref);
        var preview=write(()->plans.preview(actor,raw));
        return new Draft(1,template,rule,terms,preview.previewSha256(),new Consent(true,false),revision,spendVersion,ref);
    }
    private Ack create(String key){var d=draft(null,null,null);return write(()->plans.save(actor,null,key,d));}
    private ScheduledInvocation due(Ack ack){
        var id=ack.planId().substring(2);
        db.update("UPDATE agent_commission_plan SET next_at=? WHERE id=?",System.currentTimeMillis()-1,id);
        return new ScheduledInvocation("0",CommissionPlans.key(owner,id),1);
    }
    private int count(String table){return db.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    private long wallet(){return db.queryForObject("SELECT balance_wen FROM economy_account WHERE account_id='wallet'",Long.class);}
    private Detail detail(Ack p){return write(()->plans.detail(actor,p.planId()));}
    @Test void previewRequiresConsentAndOwnedPlanAndIdempotency(){
        var raw=new Draft(1,template,rule,null,null,null,null,null,null);
        assertFalse(write(()->plans.preview(actor,raw)).eligible());assertEquals(0,count("agent_commission_plan"));
        var ack=create("c");assertEquals(ack,create("c"));assertEquals(1,count("agent_commission_plan"));
        assertThrows(PositionSkillException.class,()->write(()->plans.save(actor,null,"c",raw)));
        for(var other:List.of(new Actor("stranger","0","client","owner"),new Actor("payer","0","client","other")))
            assertThrows(PositionSkillException.class,()->write(()->plans.detail(other,ack.planId())));
        var p=detail(ack).plan();assertEquals(1,plans.list(actor).size());
        var wake=due(ack);write(()->plans.control(actor,p.planId(),"r","revoke",new Control(null,p.spendId(),p.spendVersion())));
        job.executeScheduled(wake);assertEquals("REVOKED",detail(ack).status());assertEquals(1,wallet());verifyNoInteractions(creation);
    }
    @Test void rollbackAtEachBoundaryThenReplayOnlyOnce(){
        var ack=create("c");var wake=due(ack);
        doAnswer(call->{failAt("cursor");return null;}).when(scheduler).reschedule(any(),anyLong());
        for(String stage:List.of("create","quote","reserve","cursor")) {
            fault=stage;assertEquals(stage,assertThrows(IllegalStateException.class,()->job.executeScheduled(wake)).getMessage());
            for(String table:List.of("agent_task_meta","economy_task_quote","economy_task_charge","economy_transaction","agent_commission_run"))assertEquals(0,count(table),table);
            assertEquals(1,wallet());assertEquals("1",detail(ack).plan().revision());
        }
        fault="";job.executeScheduled(wake);job.executeScheduled(wake);
        assertEquals(1,count("agent_commission_run"));assertEquals(0,wallet());assertEquals("1",detail(ack).usedWen());
        var p=detail(ack).plan();write(()->plans.control(actor,p.planId(),"r","revoke",new Control(null,p.spendId(),"1")));
        assertEquals(0,wallet());assertEquals("1",detail(ack).usedWen());
        String task=db.queryForObject("SELECT task_id FROM agent_task_meta",String.class);
        var run=write(()->plans.history(actor,p.planId(),null)).items().getFirst();
        assertEquals(task,run.taskId());assertEquals("阅读",run.input());assertEquals(run.id(),plans.source(actor,task).runId());
        assertNull(plans.source(new Actor("other","0","client","owner"),task));
        write(()->billing.release(task(task),true));assertEquals(1,wallet());assertEquals("0",detail(ack).usedWen());
    }
    @Test void replaceDoesNotResetMonthAndOldVersionCannotRevoke(){
        var ack=create("c");job.executeScheduled(due(ack));var p=detail(ack).plan();
        db.update("UPDATE agent_task_meta SET reward_status='reviewing'");
        var edit=draft(p.planId(),p.revision(),p.spendVersion());write(()->plans.save(actor,p.planId(),"e",edit));
        assertThrows(PositionSkillException.class,()->write(()->plans.control(actor,p.planId(),"r","revoke",new Control(null,p.spendId(),"1"))));
        assertEquals("1",detail(ack).usedWen());job.executeScheduled(due(ack));
        assertEquals("MONTH_LIMIT",detail(ack).plan().pauseReason());assertEquals(1,count("agent_task_meta"));assertEquals(2,count("agent_commission_run"));
        write(()->billing.capture(task(db.queryForObject("SELECT task_id FROM agent_task_meta",String.class))));assertEquals("1",detail(ack).usedWen());
    }
    @Test void twoPlansRaceForOneWen() throws Exception {
        var first=create("a");var second=create("b");var a=due(first);var b=due(second);
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var futures=List.of(a,b).stream().map(w->pool.submit(()->{start.await();job.executeScheduled(w);return true;})).toList();
            start.countDown();for(var f:futures)assertTrue(f.get(25,TimeUnit.SECONDS));
        }
        assertEquals(0,wallet());assertEquals(1,count("agent_task_meta"));assertEquals(1,count("economy_task_charge"));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_commission_run WHERE reason='INSUFFICIENT_BALANCE'",Integer.class));
    }

    ScheduledWorkStore queue;
    @Test void queueAndRebindingDoNotTransferAuthority() {
        var policy=new FixedTenantAdmissionPolicy("0","client");
        plans=new CommissionPlans(rows,policy,queue);
        var plan=create("new");assertEquals(1,count("task_scheduled_work"));
        var cmd=due(plan);queue.reschedule(cmd.key(),System.currentTimeMillis()-1);
        var claim=queue.claimDue("",1,10000).getFirst();assertEquals(cmd.key(),claim.key());
        db.update("UPDATE agent_persona_binding SET bound_at=200");
        job.executeScheduled(new ScheduledInvocation("0",claim.key(),claim.claim().revision()));
        assertTrue(queue.succeed(claim));assertEquals("UNBOUND",detail(plan).plan().pauseReason());
        assertEquals(0,count("agent_task_meta"));assertEquals(1,wallet());
    }
    @Test void twoWorkersSameOccurrenceAndPreviousStillOpen() throws Exception {
        var plan=create("same");var wake=due(plan);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            Callable<Boolean> execute=()->{start.await();job.executeScheduled(wake);return true;};
            var first=pool.submit(execute);var second=pool.submit(execute);start.countDown();
            assertTrue(first.get(20,TimeUnit.SECONDS));assertTrue(second.get(20,TimeUnit.SECONDS));
        }
        assertEquals(1,count("agent_commission_run"));assertEquals(1,count("economy_task_charge"));
        Thread.sleep(5);job.executeScheduled(due(plan));
        assertEquals("PRIOR_OPEN",write(()->plans.history(actor,plan.planId(),null)).items().getFirst().reason());
        assertEquals(1,count("agent_task_meta"));assertEquals(0,wallet());
    }
    @Test void missingOrMismatchedChargeNeverCountsAsFree() {
        var plan=create("broken");job.executeScheduled(due(plan));
        db.update("UPDATE economy_task_charge SET payer_user_id='other'");
        assertThrows(IllegalStateException.class,()->detail(plan));
        db.update("DELETE FROM economy_task_charge");assertThrows(IllegalStateException.class,()->detail(plan));
        var p=plans.list(actor).getFirst();
        write(()->plans.control(actor,p.planId(),"stop","revoke",new Control(null,p.spendId(),p.spendVersion())));
        assertEquals("PAUSED",plans.list(actor).getFirst().state());
    }
    @Test void originalMonthTracksHeldCapturedAndReleased() {
        var a=new CommissionMapper.Authority("a",2,"p","payer","scope","WEN",2,30,"Asia/Shanghai",1,Long.MAX_VALUE,null);
        var edge=java.time.Instant.parse("2026-12-31T16:00:00Z").toEpochMilli();
        assertEquals(202701,CommissionDispatch.month(a.zone(),edge));
        var one=new CommissionMapper.Allocation("t","q","payer",27,202612,"a",a.zone(),"q","payer",27L,"CAPTURED",edge-1);
        var two=new CommissionMapper.Allocation("u","r","payer",2,202612,"a",a.zone(),"r","payer",2L,"HELD",edge-1);
        var three=new CommissionMapper.Allocation("v","s","payer",2,202612,"a",a.zone(),"s","payer",2L,"RELEASED",edge-1);
        var used=CommissionDispatch.occupied(a,202612,List.of(one,two,three));assertEquals(29,used);
        CommissionDispatch.checkLimit(a,used,1);assertThrows(PositionSkillException.class,()->CommissionDispatch.checkLimit(a,used,2));
        assertThrows(IllegalStateException.class,()->CommissionDispatch.occupied(a,202701,List.of(one)));
    }
    private DataSourceTransactionManager transactionManager;
    private <T> T proxy(Object target, Class<T> type) {
        TransactionInterceptor interceptor = new TransactionInterceptor(); interceptor.setTransactionManager(transactionManager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        ProxyFactory factory = new ProxyFactory(target); factory.setInterfaces(type); factory.addAdvice(interceptor);
        return type.cast(factory.getProxy());
    }
    private static void mapper(Object dao, Object mapper) throws Exception { field(BaseDaoImpl.class, "baseMapper", dao, mapper); }
    private static void field(Class<?> type, String name, Object target, Object value) throws Exception { Field field = type.getDeclaredField(name); field.setAccessible(true); field.set(target, value); }
    @SuppressWarnings("unchecked") private static <T> ObjectProvider<T> provider(T... values) {
        ObjectProvider<T> provider = mock(ObjectProvider.class); when(provider.getIfAvailable()).thenReturn(values.length == 0 ? null : values[0]); return provider;
    }

    @Test void realCreationQuoteAssignmentReservationAndBootstrapShareOneCommit() throws Exception {
        var jdbc=db;var source=db.getDataSource();
        jdbc.execute("DROP TABLE agent_task_meta");
        new ResourceDatabasePopulator(new ClassPathResource("db/commission-task-fixture.sql")).execute(source);
        new AgentTaskCreationOperationSchemaInitializer(jdbc).afterPropertiesSet();
        new AgentTaskRequirementSnapshotSchemaInitializer(jdbc).afterPropertiesSet();
        new AgentTaskExecutionGrantSchemaInitializer(jdbc).afterPropertiesSet();
        new AgentTaskBountyBootstrapOutboxSchemaInitializer(jdbc).afterPropertiesSet();
        var configuration=new MybatisConfiguration();configuration.setMapUnderscoreToCamelCase(true);
        for(var m:List.of(AgentTaskMetaMapper.class,AgentTaskEventMapper.class,AgentTaskCreationOperationMapper.class,
                AgentTaskExecutionGrantMapper.class,AgentTaskBountyBootstrapOutboxMapper.class,EconomyTaskBillingMapper.class,
                TaskPlanMapper.class,TaskItemMapper.class))configuration.addMapper(m);
        GlobalConfig global = new GlobalConfig(); global.setIdentifierGenerator(new DefaultIdentifierGenerator());
        MybatisSqlSessionFactoryBean bean = new MybatisSqlSessionFactoryBean(); bean.setDataSource(source);
        bean.setConfiguration(configuration); bean.setGlobalConfig(global);
        SqlSessionTemplate template = new SqlSessionTemplate(java.util.Objects.requireNonNull(bean.getObject()));
        transactionManager = new DataSourceTransactionManager(source);
        AgentTaskMetaDaoImpl tasks = new AgentTaskMetaDaoImpl(); mapper(tasks, template.getMapper(AgentTaskMetaMapper.class));
        AgentTaskEventDaoImpl eventDao = new AgentTaskEventDaoImpl(); mapper(eventDao, template.getMapper(AgentTaskEventMapper.class));
        TaskPlanDaoImpl plans = new TaskPlanDaoImpl(); mapper(plans, template.getMapper(TaskPlanMapper.class));
        TaskItemDaoImpl items = new TaskItemDaoImpl(); mapper(items, template.getMapper(TaskItemMapper.class));
        TaskServiceImpl taskService = new TaskServiceImpl();
        field(BaseServiceImpl.class, "baseDao", taskService, plans);
        field(TaskServiceImpl.class, "taskItemDao", taskService, items);
        var broker = mock(AgentTaskEventBroker.class); var events = mock(AgentEventPublisher.class);
        try(var wakeups = new AgentTaskEventAfterCommitPublisher(broker, transactionManager)) {
        AgentTaskEventWriter writer = new AgentTaskEventWriterImpl(eventDao, transactionManager, wakeups);
        AgentServiceImpl rawAgents = new AgentServiceImpl(mock(AgentRuntimeDao.class), mock(AgentIdentityService.class),
                mock(AgentPersonaDao.class), mock(AgentPersonaBindingDao.class), tasks, mock(AgentTaskMemberDao.class),
                mock(AgentLegacyTaskCompatibilityService.class), mock(AgentTaskNoteDao.class), mock(DialogueTemplateDao.class),
                provider(events), provider((TaskService) taskService), provider(), provider(),
                new AgentScopePublicationCoordinator(), new AgentSceneFeatureFlags(false, false),
                new AgentTaskMutationTransactionImpl(tasks, transactionManager), writer,
                new cn.jia.core.security.FixedTenantAdmissionPolicy("0", null));
        rawAgents.setExternalServicePolicies(org.mockito.Mockito.mock(cn.jia.agent.service.AgentExternalServicePolicyService.class));
        var requirements = new AgentTaskRequirementSnapshotServiceImpl(jdbc,
                new AgentTaskMutationTransactionImpl(tasks, transactionManager));
        rawAgents.setRequirementSnapshots(requirements);
        AgentService agents = proxy(rawAgents, AgentService.class);
        var creations = proxy(new AgentTaskCreationOperationServiceImpl(
                new AgentTaskCreationOperationDaoImpl(template.getMapper(AgentTaskCreationOperationMapper.class)),
                agents, requirements, mock(PersonalWorkspaceTaskLinkService.class),
                mock(PersonalWorkspaceTaskLinkDao.class), mock(PersonalWorkspaceDao.class),
                new tools.jackson.databind.ObjectMapper(), new cn.jia.core.security.FixedTenantAdmissionPolicy("0", null)), AgentTaskCreationOperationService.class);

        var identities=mock(AgentIdentityService.class);
        when(identities.lockActiveCanonicalAgentIdsInScope("0","client","owner",List.of("agent"))).thenReturn(List.of("agent"));
        var members=mock(AgentTaskMemberDao.class);var work=mock(AgentTaskWorkItemDao.class);
        when(members.insert(anyString(),anyString(),anyString(),any())).thenReturn(1);
        when(work.insert(anyString(),anyString(),anyString(),any())).thenReturn(1);
        var roots=new AgentTaskMutationTransactionImpl(tasks,transactionManager);
        var legacy=new AgentLegacyTaskCompatibilityService(tasks,members,work,identities,roots,writer);
        var json=new tools.jackson.databind.ObjectMapper();
        var realGrants=new AgentTaskExecutionGrantServiceImpl(new AgentTaskExecutionGrantDaoImpl(template.getMapper(AgentTaskExecutionGrantMapper.class)),
                new AgentTaskBountyBootstrapOutboxDaoImpl(template.getMapper(AgentTaskBountyBootstrapOutboxMapper.class)),
                mock(PersonalWorkspaceTaskLinkDao.class),mock(PersonalWorkspaceDao.class),legacy,identities,roots,json,requirements,
                billing,tasks,mock(AgentHostingWorkAdmission.class),mock(ScopedBenchmarkEnrollment.class));
        var runtime=mock(TaskDeliberationRuntimeLookup.class);when(runtime.ready(any())).thenReturn(true);realGrants.setDeliberationRuntime(runtime);
        var authority=mock(TaskAssigneeAuthorityService.class);
        when(authority.lockForAssignment("0","client","owner","agent")).thenReturn(new TaskAssigneeAuthorityService.Target("0","client","owner","agent",1,null));
        realGrants.setAssigneeAuthority(authority);
        var batches=new cn.jia.economy.service.impl.TaskQuoteBatchStore(template.getMapper(EconomyTaskBillingMapper.class),json);
        var realQuotes=CommissionQuoteFixture.quotes(roots,batches,requirements,realGrants,billing);
        var realJob=new CommissionJob(rows,this.plans,scheduler,new FixedTenantAdmissionPolicy("0","client"),transactionManager,creations,realQuotes,realGrants);
        var plan=create("integration");var invocation=due(plan);
        doAnswer(call->{failAt("cursor");return null;}).when(scheduler).reschedule(any(),anyLong());
        var tables=List.of("agent_task_meta","task_plan","agent_task_execution_grant","agent_task_bounty_bootstrap_outbox","economy_task_quote","economy_task_charge","agent_commission_run");
        fault="cursor";assertEquals("cursor",assertThrows(IllegalStateException.class,()->realJob.executeScheduled(invocation)).getMessage());
        for(String table:tables)assertEquals(0,count(table),table);
        assertEquals(1,wallet());fault="";realJob.executeScheduled(invocation);realJob.executeScheduled(invocation);
        for(String table:tables)assertEquals(1,count(table),table);
        assertEquals(0,wallet());assertEquals("1",detail(plan).usedWen());
        }
    }
    @Test void cardsExcludeTaskPrivateGroupsFundedAndClosedThreadsBeforeAnyMutation() {
        db.execute("ALTER TABLE agent_task_meta ADD collaboration_mode VARCHAR(20) DEFAULT 'single', ADD max_agents INT DEFAULT 1");
        db.execute("CREATE TABLE agent_task_funding(tenant_id VARCHAR(50),client_id VARCHAR(50),task_id VARCHAR(100))");
        db.update("INSERT INTO agent_task_meta(tenant_id,client_id,owner_jiacn,task_id,reward_status) VALUES('0','client','owner','t','running')");
        var chat=mock(WorkspaceConversationAccessService.class);
        var one=List.of("agent");
        var views=Map.of("11",new ConversationView("11","bounty","task:t","t",one,2,3),
                "12",new ConversationView("12","private","task:t:agent:agent","t",one,2,3),
                "13",new ConversationView("13","bounty","task:t","t",List.of("agent","unbound"),2,3),
                "14",new ConversationView("14","private","subject:TOOL_DRAFT:reserved",null,one,2,3));
        when(chat.withLockedAccessible(any(),any(),any())).thenAnswer(call->
                call.<java.util.function.Function<ConversationView,Object>>getArgument(2).apply(views.get(call.getArgument(1,String.class))));
        var bindings=mock(CommissionMapper.class,org.mockito.AdditionalAnswers.delegatesTo(rows));
        var cards=mock(ActionProposalMapper.class,org.mockito.AdditionalAnswers.delegatesTo(cardMapper));
        var proposals=new ConversationProposals(chat,cards,bindings,plans);
        java.util.function.Consumer<String> denied=id->assertEquals(404,assertThrows(PositionSkillException.class,
                ()->write(()->proposals.handle(actor,id,"resolve",null))).status());
        assertEquals(one,((Context)write(()->proposals.handle(actor,"11","resolve",null))).agents());
        var locks=org.mockito.Mockito.inOrder(bindings,cards);
        locks.verify(bindings).binding(any(),eq("agent"));
        locks.verify(cards).task(any(),eq("t"));
        for(String id:List.of("12","13","14"))denied.accept(id);
        db.update("UPDATE agent_task_meta SET max_agents=2");denied.accept("11");
        db.update("UPDATE agent_task_meta SET max_agents=1,reward_status='completed'");denied.accept("11");
        db.update("UPDATE agent_task_meta SET reward_status='assigned'");
        db.update("INSERT INTO agent_task_funding VALUES('0','client','t')");denied.accept("11");
        assertEquals(0,count("chat_action_proposal"));
    }
    @Test void privateCardsReviseConsumeOnceAndCannotCrossOwnerOrGeneration() {
        var chat=mock(cn.jia.chat.service.WorkspaceConversationAccessService.class);
        var view=new cn.jia.chat.service.WorkspaceConversationAccessService.ConversationView("11","private","agent:agent",null,List.of("agent"),2,3);
        when(chat.withLockedAccessible(any(),eq("11"),any())).thenAnswer(call->
                call.<java.util.function.Function<cn.jia.chat.service.WorkspaceConversationAccessService.ConversationView,Object>>getArgument(2).apply(view));
        var proposals=new ConversationProposals(chat,cardMapper,rows,plans);
        db.execute("CREATE TABLE chat_message(id BIGINT PRIMARY KEY,conversation_id VARCHAR(50),tenant_id VARCHAR(50),client_id VARCHAR(50),jiacn VARCHAR(50),conversation_type VARCHAR(20),sender_type VARCHAR(20),message_type VARCHAR(20),content TEXT)");
        for(int i=1;i<4;i++)db.update("INSERT INTO chat_message VALUES (?,'11','0','client','owner','juyiting','user','USER','提交摘要')",i);
        db.update("UPDATE chat_message SET content='以后每天早上八点给我整理行业新闻' WHERE id=3");
        db.execute("ALTER TABLE chat_message ADD metadata JSON");
        db.execute("CREATE TABLE chat_turn(conversation_id VARCHAR(50),tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),conversation_generation BIGINT,target_agent_id VARCHAR(50),route VARCHAR(20),state VARCHAR(20),final_message_id BIGINT,created_at BIGINT)");
        assertNull(((Suggested)write(()->proposals.handle(actor,"11","suggest",null))).suggestion());
        db.update("UPDATE chat_message SET content='八点吧' WHERE id=3");
        db.update("INSERT INTO chat_message VALUES (4,'11','0','client','owner','juyiting','agent','ASSISTANT','待核对',?)",
                """
                {"replyToMessageId":"3","conversationProposal":{"kind":"COMMISSION_CREATE","unit":"DAYS","day":0,"time":"08:00","instruction":"整理行业新闻"}}
                """);
        db.update("INSERT INTO chat_turn VALUES('11','0','client','owner',1,'agent','CHAT','PUBLISHED',4,?)",System.currentTimeMillis());
        assertNull(((Suggested)write(()->proposals.handle(actor,"11","suggest",null))).suggestion());
        db.update("UPDATE chat_turn SET conversation_generation=2");
        var suggested=(ConversationProposals.Suggested)write(()->proposals.handle(actor,"11","suggest",null));
        db.update("UPDATE chat_turn SET route='EXECUTE',state='FINAL_PERSISTED'");
        assertEquals(suggested.suggestion(),((Suggested)write(()->proposals.handle(actor,"11","suggest",null))).suggestion());
        db.update("UPDATE chat_turn SET target_agent_id='other'");
        assertNull(((Suggested)write(()->proposals.handle(actor,"11","suggest",null))).suggestion());
        db.update("UPDATE chat_turn SET target_agent_id='agent'");
        assertEquals("08:00",suggested.suggestion().time());assertEquals("3",suggested.suggestion().messageId());
        assertEquals(0,count("chat_action_proposal"));
        var input=new Request("2","1","COMMISSION_CREATE",null,null,null);
        var open=(Open)write(()->proposals.handle(actor,"11","open",input));
        assertEquals(open,write(()->proposals.handle(actor,"11","open",input)));
        assertEquals("提交摘要",open.instruction());assertEquals(0,count("agent_commission_plan"));
        var other=new Actor("second","0","client","owner");
        assertTrue(((Context)write(()->proposals.handle(other,"11","resolve",null))).items().isEmpty());
        var d=draft(null,null,null);
        var revise=new Request("2","1",input.kind(),open.card().id(),"1",d);
        var ready=(Review)write(()->proposals.handle(actor,"11","revise",revise));
        assertEquals("2",ready.card().version());assertEquals(0,count("agent_commission_plan"));
        assertThrows(PositionSkillException.class,()->write(()->proposals.handle(actor,"11","confirm",revise)));
        var confirm=new Request("2","1",input.kind(),open.card().id(),"2",d);
        assertThrows(PositionSkillException.class,()->write(()->proposals.handle(other,"11","confirm",confirm)));
        var ack=write(()->proposals.handle(actor,"11","confirm",confirm));
        assertEquals(ack,write(()->proposals.handle(actor,"11","confirm",confirm)));
        assertThrows(PositionSkillException.class,()->write(()->proposals.handle(actor,"11","cancel",confirm)));
        assertEquals(1,count("agent_commission_plan"));assertEquals(1,wallet());assertEquals(0,count("agent_task_meta"));
        var second=(Open)write(()->proposals.handle(actor,"11","open",new Request("2","2",input.kind(),null,null,null)));
        var cancel=new Request("2","2",input.kind(),second.card().id(),"1",null);
        write(()->proposals.handle(actor,"11","cancel",cancel));
        assertThrows(PositionSkillException.class,()->write(()->proposals.handle(actor,"11","revise",cancel)));
        assertThrows(PositionSkillException.class,()->write(()->proposals.handle(actor,"11","open",new Request("1","3",input.kind(),null,null,null))));
        assertEquals(1,count("agent_commission_plan"));
    }
    @Test void manualRequiresOneShotConsentAndNeverResumesOrUsesMonthBudget() {
        var p=create("pause");var paused=write(()->plans.control(actor,p.planId(),"p","pause",new Control("1",null,null)));
        var body=new CommissionJob.Once(paused.revision(),null,"1",true,false);
        assertThrows(PositionSkillException.class,()->job.runNow(actor,p.planId(),"m",new CommissionJob.Once("2",null,"1",false,false)));
        assertEquals(1,wallet());var result=job.runNow(actor,p.planId(),"m",body);
        assertEquals(result,job.runNow(actor,p.planId(),"m",body));
        assertEquals("MANUAL",result.triggerKind());assertEquals(0,wallet());assertEquals("0",detail(p).usedWen());
        assertEquals("PAUSED",detail(p).plan().state());assertEquals(0,detail(p).plan().completed());
        assertEquals(result.runId(),plans.source(actor,result.taskId()).runId());
        assertThrows(PositionSkillException.class,()->job.runNow(actor,p.planId(),"other",body));
    }
    @Test void proposalsRejectUntrustedFieldsAndUnboundEdits() {
        var json = """
                {"kind":"COMMISSION_CREATE","unit":"WEEKS","day":1,"time":"20:30","instruction":"整理新闻"}
                """;
        java.util.function.Function<String,ScheduleSuggestion> read = v -> ScheduleSuggestion.fromFinal(
                new ActionProposalMapper.Message("1",v,System.currentTimeMillis()),false);
        assertEquals("20:30",read.apply(json).time());
        for(String v:List.of("每天八点整理新闻",json.replace("20:30","25:00"),json.replace(":1,",":8,"),
                json.replace("}",",\"priceWen\":1}"),json.replace("整理新闻","https://example.com"))) assertNull(read.apply(v));
        var edit = """
                {"kind":"COMMISSION_RESCHEDULE","unit":"KEEP","day":0,"time":"08:00","instruction":""}
                """;
        assertNull(read.apply(edit));
        assertEquals("08:00",ScheduleSuggestion.fromFinal(new ActionProposalMapper.Message("1",edit,1L),true).time());
        assertNull(ScheduleSuggestion.fromFinal(new ActionProposalMapper.Message("1",json.replace("WEEKS","ONCE").replace(":1,",":0,"),1L),true));
    }
    @Test void releasedTerminalMayRedoOnceAndOnlyItsOwnerSeesNotice() {
        var plan=create("original");job.executeScheduled(due(plan));
        db.update("UPDATE agent_task_meta SET reward_status='cancelled'");
        db.update("UPDATE agent_commission_plan SET state='ENDED',next_at=null");
        var parent=write(()->plans.history(actor,plan.planId(),null,"FAILED")).items().getFirst();
        assertFalse(parent.canRedo());assertTrue(write(()->plans.history(actor,plan.planId(),null,"DONE")).items().isEmpty());
        assertEquals("CANCELLED",plans.notices(actor).getFirst().status());assertTrue(plans.notices(new Actor("other","0","client","owner")).isEmpty());
        var cmd=new CommissionJob.Once("2",parent.id(),"1",true,false);
        assertThrows(PositionSkillException.class,()->job.runNow(actor,plan.planId(),"retry",cmd));
        write(()->billing.release(task(parent.taskId()),true));
        assertTrue(write(()->plans.history(actor,plan.planId(),null)).items().getFirst().canRedo());
        var redo=job.runNow(actor,plan.planId(),"retry",cmd);assertEquals(redo,job.runNow(actor,plan.planId(),"retry",cmd));
        assertNotEquals(parent.taskId(),redo.taskId());assertEquals("ENDED",detail(plan).plan().state());
        db.update("UPDATE agent_task_meta SET reward_status='completed' WHERE task_id=?",redo.taskId());
        write(()->billing.capture(task(redo.taskId())));
        assertEquals(1,write(()->plans.history(actor,plan.planId(),null,"DONE")).items().size());
        assertThrows(PositionSkillException.class,()->job.runNow(actor,plan.planId(),"again",cmd));
    }
    @Test void latestOwnedTextAndBoundedPricingAreExplicit() {
        var mean=new TaskQuoteBatches.Summary("GROUP_MEAN","1",10,"PUBLISHED");
        assertFalse(CommissionDispatch.validPrice(mean,2,false));assertTrue(CommissionDispatch.validPrice(mean,2,true));
        assertFalse(CommissionDispatch.validPrice(new TaskQuoteBatches.Summary("GROUP_MEAN","1",0,"PUBLISHED"),2,true));
        db.execute("CREATE TABLE agent_personal_workspace_file(tenant_id VARCHAR(20),client_id VARCHAR(20),owner_jiacn VARCHAR(20),file_id VARCHAR(20),display_name VARCHAR(20),latest_version INT,source_kind VARCHAR(20),media_family VARCHAR(20),state VARCHAR(20))");
        db.execute("CREATE TABLE agent_personal_workspace_file_version(tenant_id VARCHAR(20),client_id VARCHAR(20),owner_jiacn VARCHAR(20),file_id VARCHAR(20),version INT)");
        db.update("INSERT INTO agent_personal_workspace_file VALUES('0','client','owner','file','资料',1,'UPLOAD','TEXT','ACTIVE')");
        db.update("INSERT INTO agent_personal_workspace_file_version VALUES('0','client','owner','file',1),('0','client','owner','file',2)");
        assertEquals(1,plans.materials(actor).size());assertTrue(plans.materials(new Actor("other","0","client","other")).isEmpty());
        var t=new Template("阅读","摘要","agent",Map.of("kind","REQUEST","fileId","file","inputMode","LATEST_TEXT","priceMode","BOUNDED_QUOTE_V1"),"MANUAL");
        var raw=new Draft(1,t,rule,terms,null,null,null,null,null);var preview=write(()->plans.preview(actor,raw));
        assertEquals("AT_DISPATCH",preview.pricing().get("kind"));assertFalse(preview.pricing().containsKey("amountWen"));
        var d=new Draft(1,t,rule,terms,preview.previewSha256(),new Consent(true,false),null,null,null);
        var plan=write(()->plans.save(actor,null,"file",d));db.update("UPDATE agent_personal_workspace_file SET latest_version=2");
        job.executeScheduled(due(plan));assertEquals(2,db.queryForObject("SELECT JSON_EXTRACT(snapshot_json,'$.execution.fileVersion') FROM agent_commission_run",Integer.class));
        db.update("UPDATE agent_personal_workspace_file SET state='DELETED'");
        assertThrows(PositionSkillException.class,()->write(()->plans.preview(actor,raw)));
        db.update("UPDATE agent_task_meta SET reward_status='completed'");job.executeScheduled(due(plan));
        assertEquals("MATERIAL_UNAVAILABLE",detail(plan).plan().pauseReason());assertEquals(1,count("agent_task_meta"));
    }
    @Test void redoOnlyKnownRejectedParentOnce() {
        var plan=create("redo");db.update("UPDATE economy_account SET balance_wen=0 WHERE account_id='wallet'");job.executeScheduled(due(plan));
        var rejected=write(()->plans.history(actor,plan.planId(),null)).items().getFirst();assertTrue(rejected.canRedo());
        db.update("UPDATE economy_account SET balance_wen=1 WHERE account_id='wallet'");
        var cmd=new CommissionJob.Once("2",rejected.id(),"1",true,false);
        assertThrows(PositionSkillException.class,()->job.runNow(actor,plan.planId(),"n",new CommissionJob.Once("2","other","1",true,false)));
        var result=job.runNow(actor,plan.planId(),"n",cmd);assertEquals("REDO",result.triggerKind());
        db.update("UPDATE agent_task_meta SET reward_status='completed'");
        assertThrows(PositionSkillException.class,()->job.runNow(actor,plan.planId(),"another",cmd));
        var page=write(()->plans.history(actor,plan.planId(),null));assertEquals(2,page.items().size());assertTrue(page.items().stream().noneMatch(CommissionMapper.Run::canRedo));
    }
    @Test void negotiatedWireReadsPreviewButDoesNotAuthorize() throws Exception {
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new cn.jia.agent.api.CommissionController(plans,mock(ConversationProposals.class),job)).build();
        var jwt=org.springframework.security.oauth2.jwt.Jwt.withTokenValue("fixture").header("alg","none").subject("payer")
                .claim("tenant_id","0").claim("client_id","client").claim("jiacn","owner").build();
        var auth=new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt,List.of());
        String json="""
                {"protocolVersion":1,"requestId":"preview","data":{"schemaVersion":1,
                 "template":{"title":"阅读","instruction":"摘要","agentId":"agent","capability":{"kind":"REQUEST"},"acceptance":"MANUAL"},
                 "rule":{"mode":"ONCE","start":"2099-01-01T09:00","zone":"Asia/Shanghai","misfire":"SKIP"},
                 "spendingAuthorization":{"zone":"Asia/Shanghai","throughDate":"2099-12-31","perRunWen":"1","monthlyWen":"2"}}}
                """;
        var req=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/agent/my-schedules/plans/preview")
                .contentType("application/json").characterEncoding("UTF-8").content(json);
        assertEquals(401,mvc.perform(req).andReturn().getResponse().getStatus());
        assertEquals(422,mvc.perform(req.principal(auth)).andReturn().getResponse().getStatus());
        var response=mvc.perform(req.param("features","spend.v1")).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString());
        assertTrue(response.getContentAsString().contains("FIXED_FALLBACK_V1"));assertEquals(0,count("agent_commission_plan"));
        assertEquals(400,mvc.perform(req.content(json.replace("\"schemaVersion\":1","\"schemaVersion\":1,\"payer\":\"other\""))).andReturn().getResponse().getStatus());
    }
}
