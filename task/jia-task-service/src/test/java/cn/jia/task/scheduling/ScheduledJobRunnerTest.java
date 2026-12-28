package cn.jia.task.scheduling;

import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.job.JobRegistry;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScheduledJobRunnerTest {
    @Test void idleTickDoesOneIndexReadAndNoClaimQuery() {
        var store = mock(ScheduledWorkStore.class);
        when(store.nextDelay("", java.util.Set.of(), false)).thenReturn(null);
        try (var runner = new ScheduledJobRunner(store, new JobRegistry(), new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, target -> { })) {
            assertEquals(Long.MAX_VALUE, runner.tick());
            verify(store).nextDelay("", java.util.Set.of(), false); verifyNoMoreInteractions(store);
        }
    }
    @Test void futureDeadlineDoesNotIssueDueQuery() {
        var store = mock(ScheduledWorkStore.class);
        when(store.nextDelay("", java.util.Set.of(), false)).thenReturn(7000L);
        try (var runner = new ScheduledJobRunner(store, new JobRegistry(), new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, target -> { })) {
            assertEquals(7000, runner.tick());
            verify(store).nextDelay("", java.util.Set.of(), false); verifyNoMoreInteractions(store);
            runner.close(); assertEquals(Long.MAX_VALUE, runner.tick()); verifyNoMoreInteractions(store);
        }
    }
    @Test void skippedLockedDueRowsBackOffRatherThanSpin() {
        var store = mock(ScheduledWorkStore.class);
        when(store.nextDelay("", java.util.Set.of(), false)).thenReturn(0L);
        when(store.claimDue("", 1, 60000, java.util.Set.of(), false)).thenReturn(java.util.List.of());
        try (var runner = new ScheduledJobRunner(store, new JobRegistry(), new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, target -> { })) {
            assertEquals(1000, runner.tick());
            verify(store).nextDelay("", java.util.Set.of(), false); verify(store).claimDue("", 1, 60000, java.util.Set.of(), false); verifyNoMoreInteractions(store);
        }
    }

    private JobRegistry controlRegistry() {
        var registry = new JobRegistry();
        registry.register(new ScheduledJobHandler() {
            public String getName() { return "control"; }
            public ExecutionClass executionClass() { return ExecutionClass.CONTROL; }
            public void executeScheduled(ScheduledInvocation invocation) { }
        });
        return registry;
    }
    @Test void eachLaneUsesItsOwnDeadlineWithoutClaimingFutureWork() {
        var store = mock(ScheduledWorkStore.class); var controls = java.util.Set.of("control");
        when(store.laneDelays("", controls)).thenReturn(new cn.jia.task.mapper.ScheduledWorkMapper.LaneDelays(1000L,9000L));
        try (var runner = new ScheduledJobRunner(store, controlRegistry(), new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, target -> { })) {
            assertEquals(1000, runner.tick());
            verify(store).laneDelays("", controls);
            verifyNoMoreInteractions(store);
        }
    }
    @Test void generalDueDoesNotClaimControl() {
        var store = mock(ScheduledWorkStore.class); var controls = java.util.Set.of("control");
        when(store.laneDelays("", controls)).thenReturn(new cn.jia.task.mapper.ScheduledWorkMapper.LaneDelays(null,0L));
        try (var runner = new ScheduledJobRunner(store, controlRegistry(), new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, target -> { })) {
            assertEquals(1000,runner.tick());
            verify(store).laneDelays("",controls);
            verify(store).claimDue("",1,60000,controls,false);
            verifyNoMoreInteractions(store);
        }
    }
    @Test void failedControlClaimReleasesReservedCapacityForRecovery() {
        var store = mock(ScheduledWorkStore.class); var controls = java.util.Set.of("control");
        when(store.laneDelays("", controls)).thenReturn(new cn.jia.task.mapper.ScheduledWorkMapper.LaneDelays(0L,null));
        when(store.claimDue("", 1, 60000, controls, true))
                .thenThrow(new IllegalStateException("database unavailable")).thenReturn(java.util.List.of());
        try (var runner = new ScheduledJobRunner(store, controlRegistry(), new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, target -> { })) {
            assertThrows(IllegalStateException.class, runner::tick);
            assertEquals(1000, runner.tick());
            verify(store, times(2)).claimDue("", 1, 60000, controls, true);
        }
    }


    @Test void successfulControlWorkCannotProveGeneralConsumption() throws Exception {
        var store = mock(ScheduledWorkStore.class);
        var controls = Set.of("control");
        var events = new LinkedBlockingQueue<String>();
        var work = new ScheduledWorkStore.LeasedWork(new ScheduleKey("client", "control", "cron:100", ""),
                new ScheduledWork.Claim("token", 1, 60000));
        when(store.laneDelays("", controls)).thenReturn(new cn.jia.task.mapper.ScheduledWorkMapper.LaneDelays(0L, null));
        when(store.claimDue("", 1, 60000, controls, true)).thenReturn(List.of(work));
        when(store.succeed(work)).thenReturn(true);
        try (var runner = new ScheduledJobRunner(store, controlRegistry(), new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, events::add)) {
            runner.tick("", 1);
            assertEquals("", events.poll(5, TimeUnit.SECONDS));
            verify(store).succeed(work);
            assertFalse(runner.consumedSharedWork("client", "control", 1, System.nanoTime()));
        }
    }
    @Test void completionOnlyWakesOwningPartition() throws Exception {
        checkWake("local", false, false);
    }
    @Test void releaseAlsoResumesOtherPartitionSkippedForCapacityOnce() throws Exception {
        checkWake("", true, false);
    }
    @Test void retryAlsoReturnsCapacityToBlockedGlobalPartition() throws Exception {
        checkWake("local", true, true);
    }
    @Test void sharedCompletionButNotRetryOrLocalWorkProvesConsumption() throws Exception {
        checkWake("", false, false);
        checkWake("", false, true);
    }
    private void checkWake(String owner, boolean blocked, boolean fail) throws Exception {
        String other = owner.isEmpty() ? "local" : "";
        var store = mock(ScheduledWorkStore.class);
        var registry = new JobRegistry();
        var release = new CountDownLatch(1);
        var events = new LinkedBlockingQueue<String>();
        var work = new ScheduledWorkStore.LeasedWork(new ScheduleKey("client", "job", "key", owner),
                new ScheduledWork.Claim("token", 1, 60000));
        registry.register(new ScheduledJobHandler() {
            public String getName() { return "job"; }
            public void executeScheduled(ScheduledInvocation invocation) {
                try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                if (fail) throw new IllegalStateException("retry");
            }
        });
        when(store.nextDelay(owner, Set.of(), false)).thenReturn(0L);
        when(store.claimDue(owner, 1, 60000, Set.of(), false)).thenReturn(List.of(work));
        when(store.succeed(work)).thenReturn(true);
        try (var runner = new ScheduledJobRunner(store, registry, new FixedTenantAdmissionPolicy("tenant", null),
                "", 1, 1, 1, 60000, 1000, events::add)) {
            try {
                assertEquals(Long.MAX_VALUE, runner.tick(owner, 1));
                if (blocked) {
                    assertEquals(Long.MAX_VALUE, runner.tick(other));
                    assertEquals(Long.MAX_VALUE, runner.tick(other));
                    verify(store, never()).nextDelay(other, Set.of(), false);
                }
            } finally { release.countDown(); }
            String first = events.poll(5, TimeUnit.SECONDS);
            if (blocked) assertEquals(Set.of(owner, other), Set.of(first, events.poll(5, TimeUnit.SECONDS)));
            else assertEquals(owner, first);
            long now = System.nanoTime();
            assertEquals(owner.isEmpty() && !fail, runner.consumedSharedWork("client", "job", 1, now));
            assertFalse(runner.consumedSharedWork("other", "job", 1, now));
            assertFalse(runner.consumedSharedWork("client", "other", 1, now));
            assertFalse(runner.consumedSharedWork("client", "job", 2, now));
            assertFalse(runner.consumedSharedWork("client", "job", 1, now + TimeUnit.SECONDS.toNanos(30)));
            if (fail) verify(store).retryAfter(work, 1000);
            else verify(store).succeed(work);
        }
    }
}
