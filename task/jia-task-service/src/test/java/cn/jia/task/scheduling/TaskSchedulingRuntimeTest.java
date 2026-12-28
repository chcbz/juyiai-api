package cn.jia.task.scheduling;

import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.job.JobRegistry;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RTopic;
import org.redisson.api.RedissonClient;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real coordinator and workers, no external Redis or database. */
class TaskSchedulingRuntimeTest {
    private final ScheduledWorkStore store = mock(ScheduledWorkStore.class);
    private final JobRegistry registry = new JobRegistry();
    private final RLock lock = mock(RLock.class);

    private TaskSchedulingRuntime runtime() {
        var redis = mock(RedissonClient.class);
        var topic = mock(RTopic.class);
        when(redis.getLock(anyString())).thenReturn(lock);
        when(redis.getTopic(anyString(), any())).thenReturn(topic);
        return new TaskSchedulingRuntime(store, registry, redis, new FixedTenantAdmissionPolicy("tenant", "client"),
                "", 1, 1, 1, 60000, 1000, 60000, 60000);
    }
    private static void awaitReady(SchedulingReadiness runtime) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!runtime.ready() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(runtime.ready());
    }
    @Test void ownerNeedsCommittedConsumptionAndCloseImmediatelyRevokesReadiness() throws Exception {
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        registry.register(new ScheduledJobHandler() {
            public String getName() { return "job"; }
            public void executeScheduled(ScheduledInvocation invocation) { }
        });
        var work = new ScheduledWorkStore.LeasedWork(new ScheduleKey("client", "job", "cron:100", ""),
                new ScheduledWork.Claim("token", 1, 60000));
        when(store.nextDelay("", Set.of(), false)).thenReturn(0L, (Long) null);
        when(store.claimDue("", 1, 60000, Set.of(), false)).thenReturn(List.of(work));
        when(store.succeed(work)).thenAnswer(call -> {
            entered.countDown();
            return release.await(5, TimeUnit.SECONDS);
        });
        var runtime = runtime();
        try (runtime) {
            assertFalse(runtime.ready());
            runtime.onApplicationEvent(null);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(runtime.ready());
            } finally { release.countDown(); }
            awaitReady(runtime);
        }
        assertFalse(runtime.ready());
    }
    @Test void sharedStandbyCanParticipateWithoutCallingDiscovery() throws Exception {
        when(lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(false);
        try (var runtime = runtime()) {
            runtime.onApplicationEvent(null);
            awaitReady(runtime);
            verifyNoInteractions(store);
        }
    }
    @Test void failedOwnershipCheckIsNotStandby() throws Exception {
        var checked = new CountDownLatch(1);
        when(lock.isHeldByCurrentThread()).thenAnswer(call -> {
            checked.countDown(); throw new IllegalStateException("unavailable");
        });
        try (var runtime = runtime()) {
            runtime.onApplicationEvent(null);
            assertTrue(checked.await(5, TimeUnit.SECONDS));
            assertFalse(runtime.ready());
            verifyNoInteractions(store);
        }
    }
}
