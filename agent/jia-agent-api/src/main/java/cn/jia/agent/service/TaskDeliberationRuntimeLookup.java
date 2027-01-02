package cn.jia.agent.service;

import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** Live acknowledged discussion protocol, not file-generation capability or business authority.
 * Scope belongs to the resolved executor, which may differ from the task owner. */
public interface TaskDeliberationRuntimeLookup {
    record Scope(String tenantId, String clientId, String ownerJiacn, String agentId) { }
    /** Read-only, synchronous observations. A missing channel confers no readiness. */
    interface Channels {
        void observeDiscussionChannels(Set<Scope> requested, ChannelReader reader);
    }
    interface ChannelReader {
        void accept(Scope executor, String sessionId, RecommendationCatalogLookup.Observation observation);
    }

    boolean ready(Scope scope);

    /** Check before reserving and again within the same assignment transaction.
     * Registries pin one declaration; the check is never a reusable authorization. */
    default BooleanSupplier assignmentReadiness(Scope scope) {
        return () -> ready(scope);
    }

    /** Only for the currently observed authenticated socket. No session evidence implies no match. */
    default boolean readyForRecommendation(Scope scope,String sessionId,RecommendationCatalogLookup.Observation observation) {
        return false;
    }

    /** Request-local observation only, never an admission token. */
    default Set<Scope> readyScopes(Set<Scope> requested) {
        return requested.stream().filter(this::ready).collect(Collectors.toUnmodifiableSet());
    }
}
