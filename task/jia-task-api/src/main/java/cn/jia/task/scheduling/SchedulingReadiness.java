package cn.jia.task.scheduling;

/** Live participation in shared durable scheduling, not registration or permission to claim work. */
@FunctionalInterface
public interface SchedulingReadiness {
    boolean ready();
}
