package cn.jia.agent.team;

import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.team.TeamState.*;
import java.util.*;
import java.util.function.BiFunction;

/** Internal API. Use S from the authenticated task owner or server-owned lookup only.
 * Never return Current directly. Callbacks run inside the original task transaction; no I/O. */
public interface TeamAccess extends TeamPorts.Initialization {
    boolean marked(TeamScope scope);
    <T> T locked(TeamScope scope, BiFunction<AgentTaskMetaEntity,Current,T> action);
    /** Re-read current plan, actor, physical mapping, parent and live capability; not a child grant. */
    Target requireTarget(TeamScope scope, String planId, long generation, String nodeId,
                         String workItemId, TeamState.Executor authenticated, boolean newStart);
    /** Public question is owner-only; the projection of choices into inputs is separate. */
    record Option(String optionId,String label) {}
    record Field(String fieldId,String label,List<Option> options) { public Field { options=List.copyOf(options); } }
    record Question(String questionId,String basisDigest,List<Field> fields,List<String> affectedNodeIds) {
        public Question { fields=List.copyOf(fields); affectedNodeIds=List.copyOf(affectedNodeIds); }
    }
    void ask(TeamScope scope,String planId,long generation,Question question);
    Optional<Question> pending(TeamScope scope,long generation);
    /** Owner-visible delivery pointer must refer to a real submitted delivery. */
    record Delivery(String deliveryId,String deliveryVersion,String batchSha256) {}
    Optional<Delivery> delivery(TeamScope scope,long generation);
    void submitted(TeamScope scope,String planId,long generation,Delivery delivery);

    /** Only the authenticated owner's explicit TEAM_REVISION_V1 action, not a free-text message.
     * Chat proves conversation ownership and the message origin before calling in the same transaction. */
    record Revision(String planId,long generation,long controlVersion,Delivery deliveryRef,
                    List<String> targetNodeIds,String instruction) {
        public Revision { targetNodeIds=targetNodeIds.stream().sorted().toList(); }
        @Override public String toString() { return "Revision[private]"; }
    }
    record RevisionReceipt(String operationId,String planId,long generation,long controlVersion) {}
    RevisionReceipt revise(TeamScope scope,String authenticatedPayer,String threadId,String messageId,Revision action);
}
