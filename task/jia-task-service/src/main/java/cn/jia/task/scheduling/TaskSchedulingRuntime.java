package cn.jia.task.scheduling;

import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.job.JobRegistry;
import org.redisson.api.RedissonClient;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import java.util.LinkedHashMap;
import java.util.Map;

/** Starts after registry initialization, not during bean construction. No schema changes here. */
public final class TaskSchedulingRuntime implements ApplicationListener<ApplicationReadyEvent>, SchedulingReadiness, AutoCloseable {
    private final ScheduledJobRunner runner;
    private volatile boolean running;
    private final Map<String, RedisScheduleCoordinator> coordinators = new LinkedHashMap<>();

    public TaskSchedulingRuntime(ScheduledWorkStore store, JobRegistry registry, RedissonClient redis,
            FixedTenantAdmissionPolicy scope, String nodeId, int concurrency, int controlConcurrency, int batch, long leaseMillis,
            long retryMillis, long recoveryMillis, long ownerRetryMillis) {
        runner = new ScheduledJobRunner(store, registry, scope, "", concurrency, controlConcurrency, batch, leaseMillis, retryMillis,
                target -> coordinators.get(target).wake());
        coordinators.put("", new RedisScheduleCoordinator(redis, scope, "", runner::tick, recoveryMillis, ownerRetryMillis));
        if (!nodeId.isBlank()) coordinators.put(nodeId, new RedisScheduleCoordinator(redis, scope, nodeId,
                () -> runner.tick(nodeId), recoveryMillis, ownerRetryMillis));
    }
    @Override public synchronized void onApplicationEvent(ApplicationReadyEvent event) {
        coordinators.values().forEach(RedisScheduleCoordinator::start);
        running = true;
    }
    @Override public boolean ready() {
        // Only the shared owner can complete cluster work. A subscribed standby must not
        // have to win leadership just to admit orders. Local/control ticks prove neither.
        return running && switch (coordinators.get("").participation()) {
            case UNAVAILABLE -> false;
            case STANDBY -> true;
            case OWNER -> runner.consumedSharedWork();
        };
    }
    @Override public synchronized void close() {
        running = false;
        coordinators.values().forEach(RedisScheduleCoordinator::close);
        runner.close();
    }
}
