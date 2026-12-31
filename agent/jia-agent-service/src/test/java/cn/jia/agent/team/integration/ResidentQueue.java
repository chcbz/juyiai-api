package cn.jia.agent.team.integration;

import cn.jia.agent.service.impl.team.dispatch.DispatchStore;
import cn.jia.agent.service.impl.team.dispatch.TeamDispatchJob;
import cn.jia.agent.service.impl.team.dispatch.TeamDispatchPump;
import cn.jia.agent.team.TeamWakeups;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.config.TaskSchedulingConfiguration;
import cn.jia.task.job.JobRegistry;
import cn.jia.task.mapper.CronScheduleMapper;
import cn.jia.task.mapper.ScheduledWorkMapper;
import cn.jia.task.scheduling.CronScheduleDispatcher;
import cn.jia.task.scheduling.TaskSchedulingRuntime;
import cn.jia.task.scheduling.ScheduledWorkStore;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.mybatis.spring.SqlSessionTemplate;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;

/** Test owns both endpoints. Restart only the scheduler context, retaining business and queue rows. */
final class ResidentQueue implements AutoCloseable {
    java.util.function.Function<AnnotationConfigApplicationContext,Runnable> registerIndex;
    private Process server;
    private RedissonClient redis;
    private AnnotationConfigApplicationContext scheduler;
    private final AnnotationConfigApplicationContext services;
    private final JdbcTemplate db;
    private final SqlSessionTemplate sql;
    private final PlatformTransactionManager tx;
    private final FixedTenantAdmissionPolicy scope;
    private final TeamWakeups recovery;
    private Handoff handoff;
    private long occurrenceAt;
    private volatile LeaseBarrier barrier;

    private final class LeaseBarrier {
        private final ScheduledWorkStore.LeasedWork lost;
        private final CountDownLatch arrived=new CountDownLatch(1),release=new CountDownLatch(1);
        LeaseBarrier(ScheduledWorkStore.LeasedWork lost) { this.lost=lost; }
        private String currentToken() {
            var key=lost.key();
            var tokens=db.queryForList("""
                    SELECT claim_token FROM task_scheduled_work WHERE tenant_id=? AND client_id=?
                    AND handler=? AND business_key=? AND target_node='' AND claim_until>?
                    """,String.class,scope.businessTenantId(),key.clientId(),key.handler(),key.businessKey(),
                    sql.getMapper(ScheduledWorkMapper.class).nowMillis());
            return tokens.isEmpty()?null:tokens.getFirst();
        }
        void beforeScan() {
            String token=currentToken();
            if (token==null || token.equals(lost.claim().token())) return;
            arrived.countDown();
            try {
                if (!release.await(20,TimeUnit.SECONDS)) throw new IllegalStateException("lease test timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted);
            }
        }
        void verify(ScheduledWorkStore work) throws Exception {
            try {
                assertTrue(arrived.await(30,TimeUnit.SECONDS),"same occurrence was not reclaimed");
                String token=currentToken();
                assertNotNull(token); assertNotEquals(lost.claim().token(),token);
                assertFalse(work.renewFor(lost,3000));
                assertFalse(work.succeed(lost));
                assertFalse(work.retryAfter(lost,500));
                assertEquals(token,currentToken(),"stale operations must leave the successor lease intact");
            } finally { release.countDown(); }
        }
    }

    // Fence the handoff only, never the clock, worker or admission signal. When the
    // business process restarts the new consumer sees the same unconsumed hints.
    private final class Handoff implements TeamWakeups {
        private boolean fenced;
        synchronized void fence() { fenced=true; }
        @Override public synchronized java.util.List<Due> due(String tenant,String client,Kind kind,int limit) {
            var check=barrier;
            if (check!=null) check.beforeScan();
            return fenced ? java.util.List.of() : recovery.due(tenant,client,kind,limit);
        }
        @Override public Outcome process(Due hint) { return recovery.process(hint); }
    }
    private final DispatchStore rows;
    private final TeamDispatchPump pump;

    ResidentQueue(AnnotationConfigApplicationContext services, JdbcTemplate db, SqlSessionTemplate sql,
                  PlatformTransactionManager tx, FixedTenantAdmissionPolicy scope, TeamWakeups recovery,
                  DispatchStore rows, TeamDispatchPump pump) {
        this.services=services; this.db=db; this.sql=sql; this.tx=tx;
        this.scope=scope; this.recovery=recovery; this.rows=rows; this.pump=pump;
    }

    void start(Path root) throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/task-scheduled-work-v1.sql"),
                new ClassPathResource("db/task-cron-schedule-v1.sql")).execute(db.getDataSource());
        String binary=System.getenv("CYF_REVIEW_REDIS_SERVER");
        assertTrue(binary!=null && Path.of(binary).isAbsolute() && Files.isExecutable(Path.of(binary)),
                "Set CYF_REVIEW_REDIS_SERVER to the absolute path of a local redis-server executable");
        int port;
        try (var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) { port=socket.getLocalPort(); }
        assertTrue(port>1024 && port!=16479 && port!=13306 && port!=10029);
        Path log=root.resolve("owned-redis.log");
        var builder=new ProcessBuilder(binary,"-").directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        var lib=System.getenv("CYF_REVIEW_REDIS_LIBRARY_PATH");
        if (lib!=null) builder.environment().put("LD_LIBRARY_PATH",lib);
        String password=UUID.randomUUID().toString();
        server=builder.start();
        try (var input=server.getOutputStream()) {
            input.write(("bind 127.0.0.1\nport "+port+"\nsave \"\"\nappendonly no\nrequirepass "+password+"\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while (!Files.readString(log).contains("Ready to accept connections")) {
            assertTrue(server.isAlive() && System.nanoTime()<until,"Private Redis did not bind");
            Thread.sleep(50);
        }
        assertTrue(server.isAlive());
        var config=new Config().setThreads(2).setNettyThreads(2);
        config.useSingleServer().setAddress("redis://127.0.0.1:"+port).setPassword(password)
                .setConnectionMinimumIdleSize(1).setConnectionPoolSize(8);
        redis=Redisson.create(config);
        boot(true,true);
    }

    void boot(boolean consume, boolean dispatch) throws Exception {
        stop();
        var env=services.getEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("resident", Map.of(
                "CYF_LOCAL_QUEUE_ENABLED",Boolean.toString(consume),"cyf.team.dispatch-enabled",Boolean.toString(dispatch),
                "cyf.task.scheduling.recovery-ms","1000","cyf.task.scheduling.owner-retry-ms","250")));
        scheduler=new AnnotationConfigApplicationContext();
        scheduler.setEnvironment(env);
        var beans=scheduler.getBeanFactory();
        beans.registerSingleton("redis",redis);
        beans.registerSingleton("partition",scope);
        beans.registerSingleton("transactionManager",tx);
        beans.registerSingleton("work",sql.getMapper(ScheduledWorkMapper.class));
        beans.registerSingleton("cron",sql.getMapper(CronScheduleMapper.class));
        handoff=new Handoff();
        beans.registerSingleton("wakeups",handoff);
        beans.registerSingleton("dispatchStore",rows);
        beans.registerSingleton("pump",pump);
        scheduler.register(cn.jia.task.config.JobAutoConfiguration.class,TaskSchedulingConfiguration.class,TeamDispatchJob.class);
        var startIndex=registerIndex==null?null:registerIndex.apply(scheduler);
        scheduler.refresh();
        var job=scheduler.getBean(TeamDispatchJob.class);
        scheduler.getBean("jobHandlerInitializer",org.springframework.boot.CommandLineRunner.class).run();
        var registry=scheduler.getBean(JobRegistry.class);
        assertSame(job,registry.getHandler(job.getName()));
        assertSame(scheduler.getBean(CronScheduleDispatcher.class),registry.getHandler(CronScheduleDispatcher.HANDLER));
        services.getBeanFactory().registerSingleton("job",job);
        job.onApplicationEvent(null);
        if (startIndex!=null) startIndex.run();
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM task_cron_schedule WHERE handler=? AND enabled=1",Integer.class,job.getName()));
        var runtime=scheduler.getBeanProvider(TaskSchedulingRuntime.class).getIfAvailable();
        if (!consume) { assertNull(runtime); return; }
        assertNotNull(runtime);
        assertFalse(runtime.ready(scope.clientId(),job.getName()));
        runtime.onApplicationEvent(null);
        if (barrier!=null) barrier.verify(scheduler.getBean(ScheduledWorkStore.class));
        await("shared queue consumer",()->runtime.ready(scope.clientId(),job.getName()));
    }

    void cancelCursor() {
        String name=scheduler.getBean(TeamDispatchJob.class).getName();
        scheduler.getBean(CronScheduleDispatcher.class).cancel(scope.clientId(),name,"");
        assertFalse(scheduler.getBean(TaskSchedulingRuntime.class).ready(scope.clientId(),name));
    }

    void fenceHandoff() throws Exception {
        handoff.fence();
        String query="SELECT next_fire_at FROM task_cron_schedule WHERE handler='agent.team-dispatch' AND enabled=1";
        occurrenceAt=db.queryForObject(query,Long.class);
        await("real occurrence while fenced",()->db.queryForObject(query,Long.class)>occurrenceAt);
    }

    // Replay one genuine occurrence, leave it claimed and restart without completing it.
    // No synthetic lease row, direct handler call, clock mutation or callback from the test.
    void restartAfterLostLease() throws Exception {
        var work=scheduler.getBean(ScheduledWorkStore.class);
        stop();
        var clock=sql.getMapper(ScheduledWorkMapper.class);
        String name="agent.team-dispatch";
        var key=new cn.jia.task.scheduling.ScheduleKey(scope.clientId(),name,"cron:"+occurrenceAt,"");
        work.signal(key,occurrenceAt);
        var acquired=work.claimDue("",1,3000,java.util.Set.of(name),true);
        assertEquals(1,acquired.size());
        var lost=acquired.getFirst();
        assertEquals(key,lost.key());
        assertTrue(lost.claim().expiresAt()>clock.nowMillis());
        barrier=new LeaseBarrier(lost);
        try { boot(true,true); }
        finally { barrier.release.countDown(); barrier=null; }
        await("lost occurrence replaced and retired",()->db.queryForObject(
                "SELECT COUNT(*) FROM task_scheduled_work WHERE handler=? AND business_key=?",
                Integer.class,name,key.businessKey())==0);
        assertTrue(clock.nowMillis()>=lost.claim().expiresAt());
    }

    void stop() throws Exception {
        if (scheduler==null) return;
        scheduler.close(); scheduler=null;
        services.getDefaultListableBeanFactory().destroySingleton("job");
        await("scheduler drain",()->db.queryForObject(
                "SELECT COUNT(*) FROM task_scheduled_work WHERE claim_token IS NOT NULL",Integer.class)==0);
    }

    static void await(String state, BooleanSupplier condition) throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime()<until,"Timed out waiting for "+state);
            Thread.sleep(200);
        }
    }

    @Override public void close() throws Exception {
        try { stop(); }
        finally {
            try { if (redis!=null) redis.shutdown(0,5,TimeUnit.SECONDS); }
            finally {
                if (server!=null && server.isAlive()) {
                    server.destroy();
                    if (!server.waitFor(5,TimeUnit.SECONDS)) server.destroyForcibly().waitFor();
                }
            }
        }
    }
}
