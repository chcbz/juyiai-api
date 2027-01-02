package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import java.util.List;

/** Internal only. All adapter calls join the task root transaction. No external I/O or implicit actor. */
public final class DispatchPorts {
    private DispatchPorts() {}

    public record Claim(String nodeId,String workItemId,int attemptNo,String executionId,String runId,long leaseUntil) {}

    public enum Eligibility {
        READY, NOT_ELIGIBLE, BUDGET_EXCEEDED;
        public void requireReady() {
            if (this!=READY) throw new TeamFailure(name());
        }
    }
    public interface Native extends TeamPorts.Provider {
        @Override default TeamPorts.Part part() { return TeamPorts.Part.NATIVE; }
        /** Called under the canonical identity lock before allocating a new work lease. */
        boolean busy(Executor actor);
        /** Read-only online, isolation and metering headroom check. Not an admission. */
        Eligibility eligibility(Current c,String nodeId);
        /** Persist the active CLAIMED attempt, child grant and native command; never invoke here. */
        void enqueue(Current c,Claim claim);
        /** Reconcile only the original execution. Unknown calls remain active RECONCILING. */
        void reconcile(Current c,String executionId);
    }
    public interface Close extends TeamPorts.Provider {
        @Override default TeamPorts.Part part() { return TeamPorts.Part.CLOSE; }
        /** Check for a new decision before unlocking FINAL, never in a producer's adoption transaction. */
        boolean askIfNeeded(Current c);
        /** Revalidate sealed proof; commit T3/T4 and retire attempt together, or prove rejection. */
        void consume(Current c,String executionId);
        /** Freeze authorized instructions/retained outputs, supersede the delivery and return FINAL to ready. */
        void revise(Current c,TeamAccess.Revision action,long nextGeneration,List<String> mutablePorts);
        void carry(Current c,long nextGeneration,List<String> changedNodes);
    }
    public interface Swap extends TeamPorts.Provider {
        @Override default TeamPorts.Part part() { return TeamPorts.Part.SWAP; }
        /** True only after a replacement run has been persisted. */
        boolean automatic(Current c,List<String> failedNodeIds);
    }
    public interface Replacement {
        /** Before SWAP revokes the original parent. Only creates the successor work graph. */
        void replaceGraph(Current c,Frozen successor,List<String> failedNodeIds);
    }
}
