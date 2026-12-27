package cn.jia.agent.team;

import java.util.*;

/** In-process, transaction joining adapters. No model, network or out-of-transaction effects here. */
public final class TeamPorts {
    private TeamPorts() {}
    public enum Part { DISPATCH, NATIVE, CHAT, CLOSE, SWAP }
    /** Each installed adapter explicitly attests readiness for new orders, including legacy fences. */
    public interface Provider {
        Part part();
        boolean ready(TeamScope scope);
    }
    /** Root-locked callbacks must persist the new run and business effects before returning. */
    public interface Dispatch extends Provider {
        @Override default Part part() { return Part.DISPATCH; }
        void recover(TeamState.Current current, List<String> failedNodeIds);
        boolean recoverable(TeamState.Current current);
        /** Join CLOSE for retained outputs, instruction projections and superseding delivery;
         * persist the successor generation or throw. Never dispatch the raw instruction wholesale. */
        void revise(TeamState.Current current, TeamAccess.Revision revision);
    }
    public interface Chat extends Provider {
        @Override default Part part() { return Part.CHAT; }
        /** Create/rebind the one owner thread in this transaction, no invocation or broadcast.
         * Return its persisted ID. The caller invokes Initialization.initialized, not this method. */
        String bind(TeamScope scope,String planId,long generation,String grantId,TeamState.Executor lead);
        String answer(TeamState.Current current, String questionId, String basisDigest, Map<String,String> choices);
    }
    /** Called by Chat/dispatch after durable thread binding. No plan content or execution permission. */
    public interface Initialization {
        void initialized(TeamScope scope, String planId, long generation, String grantId, String threadId);
    }
    /** Internal authenticated lead channel. No owner/payer override, amounts, materials or execution rights. */
    public interface Recruitment {
        record Proposal(String mandateId, long mandateVersion, String template, Map<String,String> assignments) {
            public Proposal { assignments=Map.copyOf(assignments); }
        }
        Map<String,Object> propose(TeamScope scope, TeamState.Executor authenticated, Proposal proposal);
        Map<String,Object> recruit(TeamScope scope, String mandateId, long mandateVersion);
    }
}
