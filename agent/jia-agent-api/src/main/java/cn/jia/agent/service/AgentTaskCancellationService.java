package cn.jia.agent.service;

/** Owner cancellation joins task execution shutdown and fixed-quote release in the root transaction. */
public interface AgentTaskCancellationService {
    Receipt cancel(String tenantId, String clientId, String ownerJiacn, String actorId,
            String taskId, long expectedTaskVersion);

    /** No legacy fallback when a route explicitly admits team plans only. */
    default Receipt cancelTeam(String tenantId, String clientId, String ownerJiacn, String actorId,
            String taskId, long expectedTaskVersion) {
        throw new UnsupportedOperationException("Team cancellation not installed");
    }

    record Receipt(String taskId, String status, long taskVersion) { }
}
