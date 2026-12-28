package cn.jia.task.scheduling;

/** Recent shared consumption and an active cluster cron in this process tenant. Admission only. */
@FunctionalInterface
public interface SchedulingReadiness {
    boolean ready(String clientId, String handler);
}
