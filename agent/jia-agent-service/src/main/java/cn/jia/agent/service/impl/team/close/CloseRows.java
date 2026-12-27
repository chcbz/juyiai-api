package cn.jia.agent.service.impl.team.close;

import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.TeamExchange.Seal;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;

/** All operations follow the same task-root lock. No recovery based on wall time or a self-reported timestamp. */
final class CloseRows {
    private static final String S="tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?";
    private final JdbcTemplate db;
    final TeamStore store;
    final AgentTaskWorkItemDao work;
    final AgentTaskMetaDao roots;
    CloseRows(JdbcTemplate db,TeamStore store,AgentTaskWorkItemDao work,AgentTaskMetaDao roots) {
        this.db=db; this.store=store; this.work=work; this.roots=roots;
    }
    static void check(boolean ok) { if (!ok) throw stale(); }
    void transaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource()))) throw unavailable();
    }
    private Object[] args(TeamScope s,Object... values) {
        var list=new ArrayList<Object>(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId()));
        list.addAll(Arrays.asList(values)); return list.toArray();
    }
    record Fence(long version,String binding,String journal) {}
    Fence fence(Current c,String execution) {
        var rows=db.query("SELECT version,SHA2(binding_json,256),SHA2(evidence_json,256) FROM agent_team_attempt WHERE "+S
                +" AND generation=? AND execution_id=? AND active=1 AND phase='STAGED' FOR UPDATE",
                (r,i)->new Fence(r.getLong(1),r.getString(2),r.getString(3)),args(c.scope(),c.run().generation(),execution));
        check(rows.size()==1); return rows.getFirst();
    }
    void drained(TeamScope s,String except) {
        check(db.query("SELECT execution_id FROM agent_team_attempt WHERE "+S+" AND active=1 AND execution_id<>? FOR UPDATE",
                (r,i)->r.getString(1),args(s,except)).isEmpty());
    }
    // Compare the entire child (both epochs) and journal (receipt, sealed time and bytes) validated by Gateway.sealed.
    // The separate versioned work update is in this same transaction. No reclaim or active-lease extension.
    void consume(Current c,Seal seal,Fence fence,String phase) {
        var s=c.scope();
        check(db.update("UPDATE agent_team_attempt SET phase=?, active=?, version=version+1,next_wake_at=? WHERE "+S
                +" AND generation=? AND execution_id=? AND run_id=? AND node_id=? AND work_item_id=? AND attempt_no=?"
                +" AND active=1 AND phase='STAGED' AND version=? AND SHA2(binding_json,256)=? AND SHA2(evidence_json,256)=?",
                phase,"REJECTED".equals(phase),System.currentTimeMillis(),s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),
                c.run().generation(),seal.executionId(),seal.runId(),seal.nodeId(),seal.workItemId(),seal.attemptNo(),
                fence.version(),fence.binding(),fence.journal())==1);
    }
    void bindDelivery(TeamScope s,String delivery,String digest) {
        // The original DAO creates version zero. Binding it to a team publication advances to the first reviewable version.
        check(db.update("UPDATE agent_task_formal_delivery SET version=1 WHERE BINARY tenant_id=BINARY ? AND BINARY client_id=BINARY ?"
                +" AND BINARY task_id=BINARY ? AND delivery_id=? AND submission_digest=? AND state='submitted' AND version=0",
                s.tenantId(),s.clientId(),s.taskId(),delivery,digest)==1);
    }
    String operationKey(TeamScope s,String payer,String operation) {
        var keys=db.query("SELECT idem_key FROM agent_team_operation WHERE "+S
                +" AND actor_id=? AND action_name='TEAM_ACCEPT' AND operation_id=? FOR UPDATE",(r,i)->r.getString(1),args(s,payer,operation));
        if (keys.size()!=1) throw missing(); return keys.getFirst();
    }
    void put(TeamScope s,long g,String kind,String ref,Object value) {
        store.basis(s,g,kind,ref,digest(value),canonical(value),System.currentTimeMillis());
    }
    <T> T get(TeamScope s,long g,String kind,String ref,Class<T> type) {
        var list=db.query("SELECT basis_json,digest FROM agent_team_basis WHERE "+S
                +" AND generation=? AND kind=? AND ref_id=? FOR SHARE",(r,i)->{
            var value=read(r.getString(1),type); check(value!=null && digest(value).equals(r.getString(2))); return value;
        },args(s,g,kind,ref));
        return list.isEmpty()?null:list.getFirst();
    }
    AgentTaskWorkItemEntity item(Current c,String node,String status) {
        var s=c.scope(); var ref=c.ref(node); var n=c.frozen().plan().node(node);
        var value=work.findByTaskAndWorkItemId(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),ref.workItemId());
        check(value!=null && TeamState.WORK_TYPE.equals(value.getWorkType()) && status.equals(value.getStatus())
                && c.frozen().target(n.slot()).executor().agentId().equals(value.getAssigneeAgentId()) && Boolean.TRUE.equals(value.getRequiredItem()));
        return value;
    }
    void update(TeamScope s,AgentTaskWorkItemEntity w,String status,String artifact,Long submitted,Long completed) {
        var d=new AgentTaskWorkItemDTO();
        d.setTaskId(s.taskId()); d.setWorkItemId(w.getWorkItemId()); d.setTitle(w.getTitle()); d.setDescription(w.getDescription());
        d.setRequiredItem(w.getRequiredItem()); d.setPriority(w.getPriority()); d.setWorkType(w.getWorkType());
        d.setDependencyJson(w.getDependencyJson()); d.setRequiredAbilities(w.getRequiredAbilities()); d.setAssigneeAgentId(w.getAssigneeAgentId());
        d.setAttemptCount(w.getAttemptCount()); d.setMaxAttempts(w.getMaxAttempts()); d.setVersion(w.getVersion()); d.setStatus(status);
        d.setResultArtifactId(artifact); d.setSubmittedAt(submitted); d.setCompletedAt(completed);
        check(work.updateByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),w.getWorkItemId(),w.getVersion(),d)==1);
    }
    void root(TeamScope s,AgentTaskMetaEntity root,String state,Long completed) {
        check(roots.updateStatusByVersionInOwnerScope(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),root.getTaskVersion(),
                state,root.getStartedAt(),completed,null)==1);
    }
}
