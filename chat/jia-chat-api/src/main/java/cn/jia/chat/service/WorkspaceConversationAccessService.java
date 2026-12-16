package cn.jia.chat.service;

import java.util.List;

/**
 * Chat-owned boundary exposing authoritative Juyiting conversation scope and lifecycle facts.
 * This service does not expose messages and does not grant runtime file access.
 */
public interface WorkspaceConversationAccessService {
    // The existing root already stores the private recipient separately. Never truncate or hash object IDs.
    static String draftKey(String code) {
        if (code == null || !code.matches("t_[A-Za-z0-9_-]{22}")) throw new IllegalArgumentException("Invalid tool code");
        return "subject:TOOL_DRAFT:" + code;
    }
    static boolean draftKeyValid(String key) {
        return key != null && key.matches("subject:TOOL_DRAFT:t_[A-Za-z0-9_-]{22}");
    }
    static boolean reserved(String key) { return key != null && key.startsWith("subject:"); }
    ConversationView requireAccessible(Scope scope, String conversationId);
    /** Holds the conversation lifecycle root in the caller transaction, before execution rows. */
    <T> T withLockedAccessible(Scope scope, String conversationId,
            java.util.function.Function<ConversationView,T> action);

    record Scope(String tenantId, String clientId, String ownerJiacn) { }

    record ConversationView(
            String conversationId,
            String scopeType,
            String scopeKey,
            String taskId,
            List<String> targetAgentIds,
            long lifecycleGeneration,
            long contextRevision) {
        public ConversationView {
            targetAgentIds = List.copyOf(targetAgentIds);
        }
    }
}
