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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real coordinator and workers, no external Redis or database. */
class TaskSchedulingRuntimeTest {
    private final ScheduledWorkStore store = mock(ScheduledWorkStore.class);
    private final JobRegistry registry = new JobRegistry();
    private final RLock lock = mock(RLock.class);
    private final ScheduledWorkStore.LeasedWork work = new ScheduledWorkStore.LeasedWork(
            new ScheduleKey("client", "job", "cron:100", ""), new ScheduledWork.Claim("token", 1, 60000));

    private TaskSchedulingRuntime runtime(long pollMillis) {
        var redis = mock(RedissonClient.class);
        var topic = mock(RTopic.class);
        when(redis.getLock(anyString())).thenReturn(lock);
        when(redis.getTopic(anyString(), any())).thenReturn(topic);
        return new TaskSchedulingRuntime(store, registry, redis, new FixedTenantAdmissionPolicy("tenant", "client"),
                "", 1, 1, 1, 60000, 1000, pollMillis, pollMillis);
    }
    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }
    private void oneOccurrence() {
        registry.register(new ScheduledJobHandler() {
            public String getName() { return "job"; }
            public void executeScheduled(ScheduledInvocation invocation) { }
        });
        when(store.nextDelay("", Set.of(), false)).thenReturn(0L, (Long) null);
        when(store.claimDue("", 1, 60000, Set.of(), false)).thenReturn(List.of(work));
        when(store.clusterCronActive("client", "job", 30000)).thenReturn(true);
    }
    @Test void ownerNeedsCommittedConsumptionAndLiveMatchingCursorAndCloseRevokesReadiness() throws Exception {
        oneOccurrence();
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(store.succeed(work)).thenAnswer(call -> {
            entered.countDown();
            return release.await(5, TimeUnit.SECONDS);
        });
        var runtime = runtime(60000);
        try (runtime) {
            assertFalse(runtime.ready("client", "job"));
            runtime.onApplicationEvent(null);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(runtime.ready("client", "job"));
            } finally { release.countDown(); }
            await(() -> runtime.ready("client", "job"));
            assertFalse(runtime.ready("other", "job"));
            assertFalse(runtime.ready("client", "other"));
            verify(store, never()).clusterCronActive(eq("other"), anyString(), anyLong());
            verify(store, never()).clusterCronActive(anyString(), eq("other"), anyLong());
            when(store.clusterCronActive("client", "job", 30000)).thenReturn(false)
                    .thenThrow(new IllegalStateException("cursor unavailable")).thenReturn(true);
            assertFalse(runtime.ready("client", "job"), "cancelled after success");
            assertFalse(runtime.ready("client", "job"), "database unavailable");
            assertTrue(runtime.ready("client", "job"));
        }
        assertFalse(runtime.ready("client", "job"));
    }
    @Test void handlerReturnWithoutSuccessfulSettlementCannotOpenAdmission() throws Exception {
        oneOccurrence();
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(store.succeed(work)).thenReturn(false);
        var afterSettlement = new CountDownLatch(1);
        when(store.nextDelay("", Set.of(), false)).thenReturn(0L).thenAnswer(call -> {
            afterSettlement.countDown(); return null;
        });
        try (var runtime = runtime(60000)) {
            runtime.onApplicationEvent(null);
            assertTrue(afterSettlement.await(5, TimeUnit.SECONDS));
            verify(store).succeed(work);
            assertFalse(runtime.ready("client", "job"));
        }
    }
    @Test void ownershipFailureAndReacquisitionRequireFreshConsumption() throws Exception {
        oneOccurrence();
        var disconnect = new AtomicBoolean();
        var disconnected = new CountDownLatch(1);
        var rediscovered = new CountDownLatch(1);
        when(lock.isHeldByCurrentThread()).thenAnswer(call -> {
            if (disconnect.compareAndSet(true, false)) {
                disconnected.countDown();
                throw new IllegalStateException("disconnected");
            }
            return true;
        });
        when(store.nextDelay("", Set.of(), false)).thenReturn(0L).thenAnswer(call -> {
            if (disconnected.getCount() == 0) rediscovered.countDown();
            return null;
        });
        when(store.succeed(work)).thenReturn(true);
        try (var runtime = runtime(20)) {
            runtime.onApplicationEvent(null);
            await(() -> runtime.ready("client", "job"));
            disconnect.set(true);
            assertTrue(rediscovered.await(5, TimeUnit.SECONDS));
            assertFalse(runtime.ready("client", "job"), "old completion cannot survive a failed Redis check");
        }
    }
    @Test void losingAndImmediatelyReacquiringLockFencesInFlightCompletion() throws Exception {
        oneOccurrence();
        var settling = new CountDownLatch(1);
        var reacquired = new CountDownLatch(1);
        var afterSettlement = new CountDownLatch(1);
        when(lock.isHeldByCurrentThread()).thenAnswer(call -> settling.getCount() != 0 || reacquired.getCount() == 0);
        when(lock.tryLock(0, TimeUnit.MILLISECONDS)).thenAnswer(call -> { reacquired.countDown(); return true; });
        when(store.succeed(work)).thenAnswer(call -> {
            settling.countDown();
            return reacquired.await(5, TimeUnit.SECONDS);
        });
        when(store.nextDelay("", Set.of(), false)).thenReturn(0L).thenAnswer(call -> {
            afterSettlement.countDown(); return null;
        });
        try (var runtime = runtime(20)) {
            runtime.onApplicationEvent(null);
            assertTrue(afterSettlement.await(5, TimeUnit.SECONDS));
            assertEquals(0, reacquired.getCount());
            assertFalse(runtime.ready("client", "job"));
        }
    }
    @Test void sharedStandbyCannotAdmitWithoutConsumptionProof() throws Exception {
        when(lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(false);
        try (var runtime = runtime(20)) {
            runtime.onApplicationEvent(null);
            verify(lock, timeout(5000).atLeast(2)).tryLock(0, TimeUnit.MILLISECONDS);
            assertFalse(runtime.ready("client", "job"));
            verifyNoInteractions(store);
        }
    }
    @Test void failedOwnershipCheckIsNotStandby() throws Exception {
        var checked = new CountDownLatch(1);
        when(lock.isHeldByCurrentThread()).thenAnswer(call -> {
            checked.countDown(); throw new IllegalStateException("unavailable");
        });
        try (var runtime = runtime(60000)) {
            runtime.onApplicationEvent(null);
            assertTrue(checked.await(5, TimeUnit.SECONDS));
            assertFalse(runtime.ready("client", "job"));
            verifyNoInteractions(store);
        }
    }
}
