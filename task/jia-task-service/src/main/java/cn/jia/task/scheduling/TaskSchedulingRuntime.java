package cn.jia.task.scheduling;

import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.job.JobRegistry;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import java.util.LinkedHashMap;
import java.util.Map;

/** Starts after registry initialization, not during bean construction. No schema changes here. */
public final class TaskSchedulingRuntime implements ApplicationListener<ApplicationReadyEvent>, SchedulingReadiness, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(TaskSchedulingRuntime.class);
    private final ScheduledWorkStore store;
    private final ScheduledJobRunner runner;
    private volatile boolean running;
    private final Map<String, RedisScheduleCoordinator> coordinators = new LinkedHashMap<>();

    public TaskSchedulingRuntime(ScheduledWorkStore store, JobRegistry registry, RedissonClient redis,
            FixedTenantAdmissionPolicy scope, String nodeId, int concurrency, int controlConcurrency, int batch, long leaseMillis,
            long retryMillis, long recoveryMillis, long ownerRetryMillis) {
        this.store = store;
        runner = new ScheduledJobRunner(store, registry, scope, "", concurrency, controlConcurrency, batch, leaseMillis, retryMillis,
                target -> coordinators.get(target).wake());
        coordinators.put("", new RedisScheduleCoordinator(redis, scope, "",
                () -> runner.tick("", coordinators.get("").ownerRound()), recoveryMillis, ownerRetryMillis));
        if (!nodeId.isBlank()) coordinators.put(nodeId, new RedisScheduleCoordinator(redis, scope, nodeId,
                () -> runner.tick(nodeId), recoveryMillis, ownerRetryMillis));
    }
    @Override public synchronized void onApplicationEvent(ApplicationReadyEvent event) {
        coordinators.values().forEach(RedisScheduleCoordinator::start);
        running = true;
    }
    @Override public boolean ready(String clientId, String handler) {
        // May run inside an order transaction. Only the coordinator thread talks to Redis.
        var shared = coordinators.get("");
        long round = shared.ownerRound();
        if (!running || !runner.consumedSharedWork(clientId, handler, round, System.nanoTime())) return false;
        try {
            return store.clusterCronActive(clientId, handler, ScheduledJobRunner.FRESH_MILLIS)
                    && running && round == shared.ownerRound()
                    && runner.consumedSharedWork(clientId, handler, round, System.nanoTime());
        } catch (RuntimeException unavailable) {
            log.warn("Cannot confirm cluster cron readiness", unavailable);
            return false;
        }
    }
    @Override public synchronized void close() {
        running = false;
        coordinators.values().forEach(RedisScheduleCoordinator::close);
        runner.close();
    }
}
