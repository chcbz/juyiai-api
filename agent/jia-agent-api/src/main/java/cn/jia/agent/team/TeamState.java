package cn.jia.agent.team;

import cn.jia.economy.task.TeamBilling;
import java.util.*;

/** Internal, never serialize these records directly to a human or an execution client. */
public final class TeamState {
    private TeamState() {}
    public static final String PURPOSE = "TEAM_PLAN_1";
    public static final String WORK_TYPE = "team_plan_1";
    public static final String GRANT_PREFIX = "team1_";
    public record Executor(String tenantId, String clientId, String ownerJiacn, String agentId, long bindingId) {}
    public record Target(String slot, Executor executor, long policyRevision, String capabilityRevision,
                         String routeDigest, String name, boolean recruiter) {
        public TeamBilling.Member member() {
            return new TeamBilling.Member(slot, executor.agentId(), executor.ownerJiacn(), executor.bindingId());
        }
    }
    public record Frozen(String planId, String planDigest, TeamPlan plan, String mode, String policyRevision,
                         String payerUserId, long taskVersion, long requirementRevision, String requirementDigest,
                         String catalogueDigest, String bindingSetDigest, String authorityDigest,
                         Map<String,Object> replacementPolicy, List<Target> targets, List<Target> alternates,
                         TeamBilling.Quote quote, String mandateId) {
        public Frozen {
            targets=List.copyOf(targets); alternates=List.copyOf(alternates); replacementPolicy=Map.copyOf(replacementPolicy);
        }
        public Target target(String slot) {
            return targets.stream().filter(t -> slot.equals(t.slot())).findFirst().orElseThrow();
        }
    }
    /** One row per S. Each update compares the previous eventVersion. Empty strings denote no ref. */
    public record Run(String planId, long generation, long assignmentRevision, String grantId, long grantVersion,
                      long controlVersion, long eventVersion, boolean paused, boolean initialized,
                      boolean replacementEnabled, int changes, long replacementVersion,
                      String reserveTransactionId, long allocationRevision, String allocationDigest, String holdState,
                      String blockedReason, long nextWakeAt) {
        public Run controls(boolean pause, boolean initialized, boolean replacement, String reason, long wake) {
            return new Run(planId,generation,assignmentRevision,grantId,grantVersion,Math.incrementExact(controlVersion),
                    Math.incrementExact(eventVersion),pause,initialized,replacement,changes,
                    replacement==replacementEnabled ? replacementVersion : Math.incrementExact(replacementVersion),
                    reserveTransactionId,allocationRevision,allocationDigest,holdState,reason,wake);
        }
    }
    public record NodeRef(String nodeId, String workItemId, String adoptedVersion, long reusedFromGeneration) {}
    public record Current(TeamScope scope, Run run, Frozen frozen, List<NodeRef> refs) {
        public Current { refs=List.copyOf(refs); }
        public NodeRef ref(String nodeId) {
            return refs.stream().filter(r -> nodeId.equals(r.nodeId())).findFirst().orElseThrow();
        }
    }
}
