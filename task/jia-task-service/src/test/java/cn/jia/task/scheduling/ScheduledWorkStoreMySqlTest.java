package cn.jia.task.scheduling;

import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.config.TaskTenantConfiguration;
import cn.jia.task.entity.ScheduledWorkRow;
import cn.jia.task.mapper.ScheduledWorkMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** Real production SQL + Spring transactions on an owned MySQL, never configured production DBs. */
@EnabledIfEnvironmentVariable(named = "CYF_REVIEW_MYSQLD", matches = ".+")
class ScheduledWorkStoreMySqlTest {
    private static Process mysql;
    private static String baseUrl;
    private static JdbcTemplate admin;
    private String database;
    private DriverManagerDataSource source;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private ScheduledWorkMapper mapper;
    private cn.jia.task.mapper.CronScheduleMapper cronMapper;
    private ScheduledWorkStore store;
    private static final ScheduleKey KEY = new ScheduleKey("client", "rent", "user", "");

    @BeforeAll static void startOwnedMysql() throws Exception {
        Path executable = Path.of(System.getenv("CYF_REVIEW_MYSQLD")).toRealPath();
        Path scratch = Files.createDirectory(Path.of(System.getenv("CYF_SCHEDULE_MYSQL_DIR")));
        Path data = Files.createDirectory(scratch.resolve("data")), log = scratch.resolve("mysql.log");
        String user = System.getProperty("user.name");
        Process init = new ProcessBuilder(executable.toString(), "--no-defaults", "--initialize-insecure",
                "--user=" + user, "--datadir=" + data, "--basedir=" + executable.getParent().getParent())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try { assertEquals(0, init.waitFor(), () -> read(log)); }
        finally { if (init.isAlive()) { init.destroy(); init.waitFor(); } }
        int port;
        do { try (var socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        } } while (port == 3306 || port == 33060 || port == 10018);
        mysql = new ProcessBuilder(executable.toString(), "--no-defaults", "--user=" + user,
                "--basedir=" + executable.getParent().getParent(), "--datadir=" + data,
                "--socket=" + scratch.resolve("mysql.sock"), "--pid-file=" + scratch.resolve("mysql.pid"),
                "--port=" + port, "--bind-address=127.0.0.1", "--mysqlx=OFF", "--skip-log-bin",
                "--innodb-buffer-pool-size=67108864")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
        baseUrl = "jdbc:mysql://127.0.0.1:" + port + "/mysql?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
        Class.forName("com.mysql.cj.jdbc.Driver");
        try {
            while (true) {
                assertTrue(mysql.isAlive(), () -> read(log));
                try (var connection = DriverManager.getConnection(baseUrl, "root", "")) {
                    assertTrue(connection.isValid(1)); break;
                } catch (SQLException starting) { Thread.sleep(100); }
            }
            admin = new JdbcTemplate(new DriverManagerDataSource(baseUrl, "root", ""));
            System.out.println("SCHEDULE_MYSQL owned=true version=" + admin.queryForObject("SELECT VERSION()", String.class));
        } catch (Throwable failure) { stopOwnedMysql(); throw failure; }
    }
    @AfterAll static void stopOwnedMysql() throws Exception {
        if (mysql != null && mysql.isAlive()) { mysql.destroy(); mysql.waitFor(); }
    }
    private static String read(Path log) { try { return Files.readString(log); } catch (Exception e) { return e.toString(); } }

    @BeforeEach void createSchema() throws Exception {
        database = "schedule_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        source = new DriverManagerDataSource(baseUrl.replace("/mysql?", "/" + database + "?"), "root", "");
        jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/task-scheduled-work-v1.sql"),
                new ClassPathResource("db/task-cron-schedule-v1.sql")).execute(source);
        manager = new DataSourceTransactionManager(source);
        mapper = mapper(new FixedTenantAdmissionPolicy("tenant", null));
        store = store("tenant", null);
    }
    private ScheduledWorkMapper mapper(FixedTenantAdmissionPolicy policy) throws Exception {
        var configuration = new MybatisConfiguration();
        configuration.addMapper(ScheduledWorkMapper.class);
        configuration.addMapper(cn.jia.task.mapper.CronScheduleMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source); factory.setConfiguration(configuration);
        // Include the actual task interceptor: new SQL explicitly owns partitioning, not HTTP context.
        factory.setPlugins(new TaskTenantConfiguration().taskPlanTenantInterceptor(policy));
        var sessions=new SqlSessionTemplate(factory.getObject());
        cronMapper=sessions.getMapper(cn.jia.task.mapper.CronScheduleMapper.class);
        return sessions.getMapper(ScheduledWorkMapper.class);
    }
    private ScheduledWorkStore store(String tenant, String client) throws Exception {
        var policy = new FixedTenantAdmissionPolicy(tenant, client);
        return new ScheduledWorkStore(mapper(policy), policy, manager);
    }
    private ScheduledWorkRow row() {
        return new TransactionTemplate(manager).execute(status -> mapper.lock("tenant", KEY));
    }
    @AfterEach void dropSchema() { if (database != null) admin.execute("DROP DATABASE `" + database + "`"); }

    @Test void tenantMaintenanceIsExcludedBeforeClientLimitAndCannotBeSettledByClientWorker() throws Exception {
        var maintenance = new ScheduleKey("", "maintenance", "scan", "");
        store.signal(maintenance, 0);
        store.signal(KEY, 1);
        var client = store("tenant", "client");
        assertThrows(IllegalArgumentException.class, () -> client.signal(maintenance, 0));
        var own = client.claimDue("", 1, 60000);
        assertEquals(List.of(KEY), own.stream().map(ScheduledWorkStore.LeasedWork::key).toList());
        assertTrue(client.succeed(own.getFirst()));
        assertNull(client.nextWake(""));
        assertNull(client.nextDelay(""));
        var tenantWork = store.claimDue("", 1, 60000).getFirst();
        assertEquals(maintenance, tenantWork.key());
        assertThrows(IllegalArgumentException.class, () -> client.succeed(tenantWork));
        assertTrue(store.succeed(tenantWork));
    }

    @Test void tenantMaintenanceRetainsTenantAndNodePartition() throws Exception {
        var maintenance = new ScheduleKey("", "maintenance", "scan", "node-a");
        store.signal(maintenance, 0);
        var other = store("other-tenant", null);
        assertNull(other.nextWake("node-a"));
        assertTrue(other.claimDue("node-a", 1, 60000).isEmpty());
        assertTrue(store.claimDue("node-b", 1, 60000).isEmpty());
        assertEquals(maintenance, store.claimDue("node-a", 1, 60000).getFirst().key());
    }

    @Test void controlSelectionIsAppliedBeforeLimitAndKeepsGeneralWorkUnclaimed() throws Exception {
        var controls = java.util.Set.of("rent");
        for (int i=0;i<40;i++) store.signal(new ScheduleKey("client", "slow", "work-"+i, ""), 0);
        store.signal(KEY, 1);
        var scoped = store("tenant", "client");
        store.signal(new ScheduleKey("foreign-client", "rent", "foreign", ""), 0);
        store.signal(new ScheduleKey("client", "rent", "node-work", "other-node"), 0);
        store("other-tenant", null).signal(KEY, 0);
        var control = scoped.claimDue("", 1, 60000, controls, true);
        assertEquals(List.of(KEY), control.stream().map(ScheduledWorkStore.LeasedWork::key).toList());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM task_scheduled_work WHERE handler='slow' AND claim_token IS NOT NULL", Integer.class));
        assertTrue(scoped.succeed(control.getFirst()));
        assertEquals(new ScheduledWorkMapper.LaneDelays(null,0L), scoped.laneDelays("", controls));
        assertNull(scoped.nextDelay("", controls, true));
        assertEquals(0L, scoped.nextDelay("", controls, false));
        var general = scoped.claimDue("", 1, 60000, controls, false);
        assertEquals("slow", general.getFirst().key().handler());
        assertTrue(scoped.claimDue("", 1, 60000, java.util.Set.of(), true).isEmpty());
        assertNull(scoped.nextDelay("", java.util.Set.of(), true));
    }

    @Test void handlerIndexMigrationPreservesPendingFactsAndCanReplay() {
        store.signal(KEY, 1); var before = row();
        jdbc.execute("ALTER TABLE task_scheduled_work DROP INDEX idx_task_scheduled_handler_due");
        var migration = new ResourceDatabasePopulator(new ClassPathResource("db/task-scheduled-handler-index-v1.sql"));
        migration.execute(source); migration.execute(source);
        assertEquals(before.state(), row().state());
        assertEquals(List.of("tenant_id", "target_node", "handler", "next_wake_at"), jdbc.queryForList(
                "SELECT column_name FROM information_schema.statistics WHERE table_schema=? AND table_name='task_scheduled_work' AND index_name='idx_task_scheduled_handler_due' ORDER BY seq_in_index", String.class, database));
    }

    @Test void notificationJoinsBusinessRollbackAndCommit() {
        jdbc.execute("CREATE TABLE business_fact (id INT PRIMARY KEY)");
        var tx = new TransactionTemplate(manager);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO business_fact VALUES (1)"); store.signal(KEY, 0);
            throw new IllegalStateException("business rollback");
        }));
        assertNull(row());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM business_fact", Integer.class));
        tx.executeWithoutResult(status -> { jdbc.update("INSERT INTO business_fact VALUES (2)"); store.signal(KEY, 0); });
        assertEquals(1, row().getRequestedRevision());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM business_fact", Integer.class));
    }
    @Test void scheduleWriteFailureRollsBackBusinessFact() {
        jdbc.execute("CREATE TABLE business_fact (id INT PRIMARY KEY)");
        assertThrows(RuntimeException.class, () -> new TransactionTemplate(manager).executeWithoutResult(status -> {
            jdbc.update("INSERT INTO business_fact VALUES (1)");
            store.signal(new ScheduleKey("client", "rent", null, ""), 0);
        }));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM business_fact", Integer.class));
    }
    @Test void claimCommitsBeforeCallbackAndEventsDuringExecutionSurvive() throws Exception {
        store.signal(KEY, 0);
        var lease = store.claimDue("", 1, 60000).getFirst();
        // Separate connection/thread would block if claim retained its row lock.
        try (var executor = Executors.newSingleThreadExecutor()) {
            executor.submit(() -> store.signal(KEY, 0)).get(5, TimeUnit.SECONDS);
        }
        assertTrue(store.succeed(lease));
        assertNotNull(store.nextWake(""));
        var next = store.claimDue("", 1, 60000).getFirst();
        assertTrue(next.claim().revision() > lease.claim().revision());
        assertTrue(store.succeed(next)); assertNull(store.nextWake(""));
    }
    @Test void concurrentWorkersCannotBothClaimSameRevision() throws Exception {
        store.signal(KEY, 0);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Integer> work = () -> { start.await(); return store.claimDue("", 1, 60000).size(); };
            var a = executor.submit(work); var b = executor.submit(work); start.countDown();
            assertEquals(1, a.get(5, TimeUnit.SECONDS) + b.get(5, TimeUnit.SECONDS));
        }
    }
    @Test void skipLockedDoesNotWaitOnAnotherWorker() throws Exception {
        store.signal(KEY, 0);
        var held = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var locker = executor.submit(() -> new TransactionTemplate(manager).executeWithoutResult(status -> {
                mapper.lock("tenant", KEY); held.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
            }));
            try {
                assertTrue(held.await(5, TimeUnit.SECONDS));
                assertTrue(executor.submit(() -> store.claimDue("", 1, 60000)).get(3, TimeUnit.SECONDS).isEmpty());
            } finally { release.countDown(); }
            locker.get(5, TimeUnit.SECONDS);
        }
    }
    @Test void atomicScheduleMatchesStateMachineAcrossClaimAndCancellation() {
        long future = mapper.nowMillis() + 300_000;
        var expected = ScheduledWork.empty();
        store.reschedule(KEY, future);
        expected = expected.reschedule(future);
        assertStored(expected);
        store.signal(KEY, future + 100);
        assertStored(expected = expected.signal(future + 100));
        store.signal(KEY, 0);
        assertStored(expected = expected.signal(0));
        var leased = store.claimDue("", 1, 60_000).getFirst();
        expected = expected.acquire(1, leased.claim().expiresAt(), leased.claim().token()).work();
        store.signal(KEY, future);
        assertStored(expected = expected.signal(future));
        store.reschedule(KEY, future + 100);
        assertStored(expected = expected.reschedule(future + 100));
        store.signal(KEY, future - 100);
        assertStored(expected = expected.signal(future - 100));
        assertTrue(store.succeed(leased));
        expected = expected.succeed(leased.claim(), mapper.nowMillis()).orElseThrow();
        assertStored(expected);
        store.cancel(KEY);
        store.signal(KEY, future);
        assertStored(expected.cancel().signal(future));
    }

    private void assertStored(ScheduledWork expected) {
        var stored = row();
        assertEquals(expected, stored.state());
        assertEquals(expected.nextWakeAt(), stored.getNextWakeAt());
    }

    @Test void concurrentNotificationsCoalesceWithoutLostRevision() throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Void> send = () -> { start.await(); store.signal(KEY, 0); return null; };
            var a = executor.submit(send); var b = executor.submit(send); start.countDown();
            a.get(5, TimeUnit.SECONDS); b.get(5, TimeUnit.SECONDS);
        }
        assertEquals(2, row().getRequestedRevision());
        assertEquals(1, store.claimDue("", 10, 60000).size());
    }
    @Test void discoveryPartitionsBeforeLimitAndKeepsNodeAffinity() throws Exception {
        store("other-tenant", null).signal(KEY, 0);
        store.signal(new ScheduleKey("aaa-other-client", "rent", "user", ""), 0);
        store.signal(new ScheduleKey("client", "rent", "user", "node-a"), 0);
        store.signal(KEY, 0);
        var scoped = store("tenant", "client");
        assertEquals(List.of(KEY), scoped.claimDue("", 1, 60000).stream().map(ScheduledWorkStore.LeasedWork::key).toList());
        assertEquals(1, scoped.claimDue("node-a", 1, 60000).size());
        assertTrue(scoped.claimDue("node-b", 1, 60000).isEmpty());
        assertEquals(1, store("other-tenant", null).claimDue("", 1, 60000).size());
        assertThrows(IllegalArgumentException.class, () -> scoped.signal(new ScheduleKey("other-client", "rent", "x", ""), 0));
    }
    @Test void expiredClaimCanRecoverAfterRecreatingStoreButOldTokenCannotSettle() throws Exception {
        store.signal(KEY, 0); var old = store.claimDue("", 1, 60000).getFirst();
        jdbc.update("UPDATE task_scheduled_work SET claim_until=0, next_wake_at=0");
        var recovered = store("tenant", null);
        var current = recovered.claimDue("", 1, 60000).getFirst();
        assertEquals(old.claim().revision(), current.claim().revision());
        assertNotEquals(old.claim().token(), current.claim().token());
        assertFalse(store.succeed(old)); assertTrue(recovered.succeed(current));
    }
    @Test void cancellationAndReplacementWinOverOldRetry() {
        store.signal(KEY, 0); var claimed = store.claimDue("", 1, 60000).getFirst();
        store.cancel(KEY);
        assertTrue(store.retry(claimed, Long.MAX_VALUE)); assertNull(store.nextWake(""));
        store.signal(KEY, 0); claimed = store.claimDue("", 1, 60000).getFirst();
        store.reschedule(KEY, Long.MAX_VALUE - 1);
        assertTrue(store.retry(claimed, Long.MAX_VALUE)); assertEquals(Long.MAX_VALUE - 1, store.nextWake(""));
    }
    @Test void cancelExpiredClaimDoesNotResurrectWork() {
        store.signal(KEY, 0); store.claimDue("", 1, 60000); store.cancel(KEY);
        jdbc.update("UPDATE task_scheduled_work SET claim_until=0, next_wake_at=0");
        assertTrue(store.claimDue("", 1, 60000).isEmpty()); assertNull(store.nextWake(""));
        store.cancel(KEY); // no duplicate revision from repeated cancellation
        assertEquals(2, row().getRequestedRevision());
    }
    @Test void versionCasRejectsStaleSnapshot() {
        store.signal(KEY, 0); var stale = row(); store.signal(KEY, 0);
        var update = ScheduledWorkRow.of("tenant", KEY, stale.state().cancel());
        assertEquals(0, mapper.replace(update, stale.getVersion()));
        assertEquals(2, row().getRequestedRevision());
    }
    @Test void renewalKeepsTokenButAdvancesRecoveryDeadline() {
        store.signal(KEY, 0); var claimed = store.claimDue("", 1, 60000).getFirst();
        long until = claimed.claim().expiresAt() + 60000;
        assertTrue(store.renew(claimed, until)); assertEquals(until, store.nextWake(""));
        assertTrue(store.succeed(claimed)); assertNull(store.nextWake(""));
    }
    @Test void workerOperationsRejectAmbientWalletTransaction() {
        store.signal(KEY, 0); var claimed = store.claimDue("", 1, 60000).getFirst();
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThrows(IllegalStateException.class, () -> store.claimDue("", 1, 60000));
            assertThrows(IllegalStateException.class, () -> store.succeed(claimed));
        });
        assertTrue(store.succeed(claimed));
    }
    @Test void databaseUsesExactKeysAndDeadlineIndex() {
        store.signal(KEY, 0);
        store.signal(new ScheduleKey("client", "rent", "user ", ""), 0);
        store.signal(new ScheduleKey("client", "rent", "USER", ""), 0);
        assertEquals(3, store.claimDue("", 10, 60000).size());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=? AND table_name='task_scheduled_work' AND index_name='idx_task_scheduled_due' AND column_name='next_wake_at'", Integer.class, database));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema=? AND constraint_type='CHECK'", Integer.class, database));
    }
    @Test void noticesAreAfterCommitCoalescedAndAbsentOnRollback() {
        var notices = new java.util.ArrayList<ScheduleKey>();
        var notifying = new ScheduledWorkStore(mapper, new FixedTenantAdmissionPolicy("tenant", null), manager, notices::add);
        var tx = new TransactionTemplate(manager);
        tx.executeWithoutResult(status -> {
            notifying.signal(KEY, 0); notifying.signal(KEY, 0);
            assertTrue(notices.isEmpty());
        });
        assertEquals(List.of(KEY), notices);
        notices.clear();
        tx.executeWithoutResult(status -> { notifying.signal(KEY, 0); status.setRollbackOnly(); });
        assertTrue(notices.isEmpty()); assertEquals(2, row().getRequestedRevision());
    }
    @Test void transportFailureAfterCommitDoesNotTurnCommittedFactIntoFailure() {
        var notifying = new ScheduledWorkStore(mapper, new FixedTenantAdmissionPolicy("tenant", null), manager,
                key -> { throw new IllegalStateException("notification transport down"); });
        assertDoesNotThrow(() -> notifying.signal(KEY, 0));
        assertEquals(1, store.claimDue("", 1, 60000).size());
    }
    @Test void nestedTransactionsKeepIndependentCommitNotices() {
        var notices = new java.util.ArrayList<ScheduleKey>();
        var notifying = new ScheduledWorkStore(mapper, new FixedTenantAdmissionPolicy("tenant", null), manager, notices::add);
        var innerKey = new ScheduleKey("client", "rent", "other-user", "");
        var inner = new TransactionTemplate(manager);
        inner.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            notifying.signal(KEY, 0);
            inner.executeWithoutResult(nested -> notifying.signal(innerKey, 0));
            assertEquals(List.of(innerKey), notices);
            status.setRollbackOnly();
        });
        assertNull(row()); assertEquals(List.of(innerKey), notices);
    }
    @Test void nearestDeadlineUsesDatabaseClockAndIdleDoesNotBecomeZero() {
        assertNull(store.nextDelay("")); store.signal(KEY, 0); assertEquals(0L, store.nextDelay(""));
        long future = mapper.nowMillis() + 60000;
        store.reschedule(KEY, future);
        assertTrue(store.nextDelay("") > 0 && store.nextDelay("") <= 60000);
    }
    @Test void runnerDoesNotHoldClaimTransactionOrInterruptAcceptedWorkOnClose() throws Exception {
        var registry = new cn.jia.task.job.JobRegistry();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var finished = new CountDownLatch(1);
        registry.register(new ScheduledJobHandler() {
            public String getName() { return "rent"; }
            public void executeScheduled(ScheduledInvocation invocation) throws Exception {
                assertEquals("tenant", invocation.tenantId()); assertEquals(KEY, invocation.key());
                entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS));
            }
        });
        var runner = new ScheduledJobRunner(store, registry, new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, target -> finished.countDown());
        store.signal(KEY, 0);
        try {
            runner.tick(); assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(Long.MAX_VALUE, runner.tick());
            store.signal(KEY, 0); runner.close(); release.countDown();
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertNull(row().getClaimToken()); assertEquals(2, row().getRequestedRevision());
            assertEquals(1, store.claimDue("", 1, 60000).size());
        } finally { release.countDown(); runner.close(); }
    }
    @Test void unavailableHandlerIsRetriedNotDeletedOrInvokedThroughLegacyPath() throws Exception {
        var registry = new cn.jia.task.job.JobRegistry(); var calls = new java.util.concurrent.atomic.AtomicInteger();
        registry.register(new cn.jia.task.job.JobHandler() {
            public String getName() { return "rent"; }
            public String execute(cn.jia.task.job.JobContext context) { calls.incrementAndGet(); return null; }
        });
        var finished = new CountDownLatch(1);
        try (var runner = new ScheduledJobRunner(store, registry, new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 60000, target -> finished.countDown())) {
            store.signal(KEY, 0); runner.tick(); assertTrue(finished.await(5, TimeUnit.SECONDS));
            assertEquals(0, calls.get()); assertNull(row().getClaimToken());
            assertTrue(store.nextDelay("") > 0);
        }
    }

    private CronScheduleDispatcher cron() {
        var registry=new cn.jia.task.job.JobRegistry();
        registry.register(new ScheduledJobHandler() {
            public String getName() {return "hourly";}
            public void executeScheduled(ScheduledInvocation invocation) { }
        });
        return new CronScheduleDispatcher(cronMapper,mapper,store,new FixedTenantAdmissionPolicy("tenant",null),registry,manager);
    }
    private CronSchedule cronDefinition() {
        return new CronSchedule("client","hourly","","0 0 * * * *","UTC",CronSchedule.Misfire.COALESCE);
    }
    private ScheduledInvocation cronInvocation() {
        return new ScheduledInvocation("tenant",new ScheduleKey("client",CronScheduleDispatcher.HANDLER,"hourly",""),1);
    }
    private long makeCronOverdue() {
        long due=mapper.nowMillis()-7200000;
        jdbc.update("UPDATE task_cron_schedule SET next_fire_at=?",due);return due;
    }
    @Test void admissionRequiresLiveClusterCursorInExactPartition() throws Exception {
        var cron = cron();
        var other = store("other", null);
        cron.register(new CronSchedule("client","hourly","node","0 0 * * * *","UTC",CronSchedule.Misfire.COALESCE));
        assertFalse(store.clusterCronActive("client", "hourly", 30000));
        cron.register(cronDefinition());
        assertTrue(store.clusterCronActive("client", "hourly", 30000));
        assertFalse(other.clusterCronActive("client", "hourly", 30000));
        assertFalse(store.clusterCronActive("other", "hourly", 30000));
        assertFalse(store.clusterCronActive("client", "other", 30000));
        cron.cancel("client", "hourly", "");
        assertFalse(store.clusterCronActive("client", "hourly", 30000));
        jdbc.update("UPDATE task_cron_schedule SET next_fire_at=? WHERE target_node=''", mapper.nowMillis()+60000);
        assertFalse(store.clusterCronActive("client", "hourly", 30000), "disabled with future cursor");
        jdbc.update("UPDATE task_cron_schedule SET enabled=1,next_fire_at=NULL WHERE target_node=''");
        assertFalse(store.clusterCronActive("client", "hourly", 30000), "exhausted cursor");
        jdbc.update("UPDATE task_cron_schedule SET next_fire_at=? WHERE target_node=''", mapper.nowMillis()-60000);
        assertFalse(store.clusterCronActive("client", "hourly", 30000), "stalled cursor");
    }
    @Test void admissionHoldsSharedCursorLockUntilCommitThenCancelCompletes() throws Exception {
        var cron = cron();
        cron.register(cronDefinition());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cancellation = new TransactionTemplate(manager).execute(status -> {
                assertTrue(store.clusterCronActive("client", "hourly", 30000));
                var pending = executor.submit(() -> cron.cancel("client", "hourly", ""));
                // Observe the actual InnoDB wait, not merely a thread that has yet to run.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (jdbc.queryForObject("""
                        SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                        JOIN performance_schema.data_locks l ON l.ENGINE=w.ENGINE
                          AND l.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID
                        WHERE l.OBJECT_SCHEMA=? AND l.OBJECT_NAME='task_cron_schedule'
                          AND l.LOCK_MODE LIKE 'S%'
                        """, Integer.class, database) == 0) {
                    assertFalse(pending.isDone(), "cancel finished before admission committed");
                    assertTrue(System.nanoTime() < deadline, "cancel did not wait for a shared cursor lock");
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
                return pending;
            });
            cancellation.get(5, TimeUnit.SECONDS);
        }
        assertFalse(store.clusterCronActive("client", "hourly", 30000));
    }
    private void cancelIndependently(CronScheduleDispatcher cron) {
        var other = new TransactionTemplate(manager);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        other.executeWithoutResult(status -> {
            jdbc.execute("SET SESSION innodb_lock_wait_timeout=2");
            cron.cancel("client", "hourly", "");
        });
    }
    @Test void admissionSeesCommittedCancellationDespiteOlderRepeatableReadSnapshot() {
        var cron = cron();
        cron.register(cronDefinition());
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        tx.executeWithoutResult(status -> {
            String snapshot = "SELECT enabled FROM task_cron_schedule";
            assertTrue(jdbc.queryForObject(snapshot, Boolean.class));
            cancelIndependently(cron);
            assertTrue(jdbc.queryForObject(snapshot, Boolean.class), "snapshot still predates cancellation");
            assertFalse(store.clusterCronActive("client", "hourly", 30000));
        });
    }
    @Test void repeatedAdmissionDoesNotReuseMyBatisSessionResult() {
        cron().register(cronDefinition());
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertTrue(store.clusterCronActive("client", "hourly", 30000));
            makeCronOverdue(); // JDBC change in the same transaction, invisible to the mapper cache.
            assertFalse(store.clusterCronActive("client", "hourly", 30000));
        });
    }
    @Test void readOnlyReadinessDoesNotBlockCancellation() {
        var cron = cron();
        cron.register(cronDefinition());
        var read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.executeWithoutResult(status -> {
            assertTrue(store.clusterCronActive("client", "hourly", 30000));
            cancelIndependently(cron);
        });
        assertFalse(store.clusterCronActive("client", "hourly", 30000));
    }
    @Test void cronRestartAndRepeatedWakeCannotMintAnotherOccurrence() {
        var cron=cron();cron.register(cronDefinition());long due=makeCronOverdue();
        cron.register(cronDefinition());
        assertEquals(due,jdbc.queryForObject("SELECT next_fire_at FROM task_cron_schedule",Long.class));
        cron.executeScheduled(cronInvocation());cron.executeScheduled(cronInvocation());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM task_scheduled_work WHERE handler='hourly'",Integer.class));
        var leased=store.claimDue("",10,60000).stream().filter(work->work.key().handler().equals("hourly")).findFirst().orElseThrow();
        assertEquals("cron:"+due,leased.key().businessKey());assertTrue(store.succeed(leased));
        assertTrue(jdbc.queryForObject("SELECT next_fire_at FROM task_cron_schedule",Long.class)>mapper.nowMillis());
        assertFalse(store.succeed(leased));
        cron.executeScheduled(cronInvocation());
        assertEquals(0, hourlyRows());
    }
    private int hourlyRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM task_scheduled_work WHERE handler='hourly'", Integer.class);
    }
    @Test void occurrenceSurvivesRetryRenewalAndConcurrentSignalUntilFinalSuccess() {
        var cron=cron(); cron.register(cronDefinition()); makeCronOverdue(); cron.executeScheduled(cronInvocation());
        var first=store.claimDue("",1,60000).getFirst();
        assertTrue(store.renewFor(first,120000));
        assertTrue(store.retry(first,mapper.nowMillis()+60000));
        assertEquals(1,hourlyRows());
        store.signal(first.key(),0);
        var second=store.claimDue("",1,60000).getFirst();
        assertFalse(store.succeed(first));
        store.signal(second.key(),0);
        assertTrue(store.succeed(second));
        assertEquals(1,hourlyRows());
        var last=store.claimDue("",1,60000).getFirst();
        assertTrue(store.succeed(last));
        assertEquals(0,hourlyRows());
    }
    @Test void unregisteredUnadvancedAndNonCanonicalKeysKeepTheirFence() {
        var def=cronDefinition();
        store.signal(def.occurrence(10),0);
        assertTrue(store.succeed(store.claimDue("",1,60000).getFirst()));
        cron().register(def);
        for (String key : List.of("cron:01", "cron:bad", "cron:9223372036854775807", "reusable")) {
            store.signal(new ScheduleKey("client","hourly",key,""),0);
            assertTrue(store.succeed(store.claimDue("",1,60000).getFirst()));
        }
        assertEquals(5,hourlyRows());
    }
    @Test void cronCursorAndOccurrenceRollbackWithOuterBusinessTransaction() {
        var cron=cron();cron.register(cronDefinition());long due=makeCronOverdue();
        assertThrows(IllegalStateException.class,()->new TransactionTemplate(manager).executeWithoutResult(status->{
            cron.executeScheduled(cronInvocation());throw new IllegalStateException("rollback");
        }));
        assertEquals(due,jdbc.queryForObject("SELECT next_fire_at FROM task_cron_schedule",Long.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM task_scheduled_work WHERE handler='hourly'",Integer.class));
        cron.executeScheduled(cronInvocation());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM task_scheduled_work WHERE handler='hourly'",Integer.class));
    }
    @Test void cronTwoOwnersReconcileOnlyOneOriginalOccurrence() throws Exception {
        var cron=cron();cron.register(cronDefinition());makeCronOverdue();var start=new CountDownLatch(1);
        try(var executor=Executors.newFixedThreadPool(2)) {
            Callable<Void> task=()->{start.await();cron.executeScheduled(cronInvocation());return null;};
            var first=executor.submit(task);var second=executor.submit(task);start.countDown();
            first.get(10,TimeUnit.SECONDS);second.get(10,TimeUnit.SECONDS);
        }
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM task_scheduled_work WHERE handler='hourly'",Integer.class));
        assertEquals(1L,jdbc.queryForObject("SELECT requested_revision FROM task_scheduled_work WHERE handler='hourly'",Long.class));
    }
    @Test void cronCancellationRetainsAcceptedWorkAndRejectsForeignScope() {
        var cron=cron();cron.register(cronDefinition());makeCronOverdue();cron.executeScheduled(cronInvocation());
        assertThrows(IllegalArgumentException.class,()->cron.executeScheduled(new ScheduledInvocation("foreign",cronInvocation().key(),1)));
        cron.cancel("client","hourly","");cron.executeScheduled(cronInvocation());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM task_scheduled_work WHERE handler='hourly' AND due_at IS NOT NULL",Integer.class));
        assertFalse(jdbc.queryForObject("SELECT enabled FROM task_cron_schedule",Boolean.class));
        assertNull(jdbc.queryForObject("SELECT due_at FROM task_scheduled_work WHERE handler='task.cron-dispatch'",Long.class));
    }

}
