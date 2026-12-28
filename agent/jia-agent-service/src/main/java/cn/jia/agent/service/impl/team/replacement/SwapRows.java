package cn.jia.agent.service.impl.team.replacement;

import cn.jia.agent.dao.*;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.impl.team.core.TeamFailure;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.replacement.SwapRules.*;

/** All queries run behind the existing S root. No model, wallet or execution side effects. */
final class SwapRows {
    private static final String S="tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?";
    private final JdbcTemplate db;
    private final AgentTaskWorkItemDao work;
    private final AgentTaskMemberDao members;
    SwapRows(JdbcTemplate db,AgentTaskWorkItemDao work,AgentTaskMemberDao members) {
        this.db=db; this.work=work; this.members=members;
    }
    private boolean exists(TeamScope s,String sql,Object... tail) {
        var args=new ArrayList<Object>(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId()));
        args.addAll(Arrays.asList(tail));
        return !db.query("SELECT 1 FROM "+sql+" LIMIT 1 FOR UPDATE",(r,i)->1,args.toArray()).isEmpty();
    }
    String authoritySource(Current c) {
        var s=c.scope();
        // A failed-work recovery can advance generation without changing this assignment.
        var sources=db.query("SELECT basis_json FROM agent_team_basis WHERE "+S
                        +" AND kind='SWAP_AUTHORITY' AND ref_id=? AND generation<=? AND digest=? FOR SHARE",
                (r,i)->r.getString(1),s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),
                c.run().planId(),c.run().generation(),c.frozen().authorityDigest());
        if (sources.size()!=1) throw stale();
        return cn.jia.agent.service.impl.team.core.TeamJson.read(sources.getFirst(),String.class);
    }
    record Failure(List<String> failed,List<String> slots,Set<String> changed,boolean contribution) {}
    Failure inspect(Current c) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource()))) throw unavailable();
        var s=c.scope(); var plan=c.frozen().plan();
        check(!exists(s,"agent_team_attempt WHERE "+S+" AND (active<>0 OR phase NOT IN ('FAILED','NOT_STARTED','WITHDRAWN','REJECTED','ADOPTED','SUBMITTED'))"));
        var history=work.listByTaskForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),501);
        var items=new HashMap<String,AgentTaskWorkItemEntity>();
        for (var w:history) check(TeamState.WORK_TYPE.equals(w.getWorkType()) && items.put(w.getWorkItemId(),w)==null);
        var failed=new ArrayList<String>();
        for (var ref:c.refs()) {
            var w=items.get(ref.workItemId()); var node=plan.node(ref.nodeId());
            check(w!=null && c.frozen().target(node.slot()).executor().agentId().equals(w.getAssigneeAgentId()));
            if ("failed".equals(w.getStatus())) {
                check(ref.adoptedVersion().isEmpty() && exists(s,"agent_team_attempt WHERE "+S
                        +" AND generation=? AND node_id=? AND work_item_id=? AND attempt_no=? AND active=0 AND phase IN ('FAILED','REJECTED','NOT_STARTED')",
                        c.run().generation(),ref.nodeId(),ref.workItemId(),w.getAttemptCount()));
                failed.add(ref.nodeId());
            }
        }
        var slots=slots(plan,failed); var changed=new TreeSet<>(failed);
        boolean added;
        do {
            added=false;
            for (var n:plan.nodes()) if (n.upstream().stream().anyMatch(e->changed.contains(e.nodeId()))) added|=changed.add(n.nodeId());
        } while (added);
        if (history.size()+changed.size()>500) throw new TeamFailure("TEAM_LIMIT");
        boolean contribution=false;
        for (var n:plan.nodes()) {
            var ref=c.ref(n.nodeId()); var w=items.get(ref.workItemId());
            if (changed.contains(n.nodeId())) check(Set.of("failed","pending","ready").contains(w.getStatus()));
            else check("completed".equals(w.getStatus()) && !ref.adoptedVersion().isEmpty());
            // Node -> slot is immutable across all successor plans. Do not scope this query to the current generation.
            if (slots.contains(n.slot())) contribution|=exists(s,"agent_team_node_ref WHERE "+S+" AND node_id=? AND (adopted_version<>'' OR reused_from_generation<>0)",n.nodeId())
                    || exists(s,"agent_team_attempt WHERE "+S+" AND node_id=? AND phase IN ('ADOPTED','SUBMITTED')",n.nodeId());
        }
        // A formal batch includes every required slot, even after that batch was superseded by a revision.
        contribution|=exists(s,"agent_team_basis WHERE "+S+" AND kind IN ('DELIVERY','REVISION_ROUND','REVISION_SCOPE')");
        return new Failure(List.copyOf(failed),slots,Set.copyOf(changed),contribution);
    }
    void roster(Current c,Frozen next,AgentTaskMetaEntity root,boolean automatic,long now) {
        var s=c.scope();
        for (var t:c.frozen().targets()) {
            String agent=t.executor().agentId();
            var old=members.findByTaskAndAgentForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),agent);
            String role=t.slot().equals(next.plan().lead().slot())?"coordinator":"worker";
            check(old!=null && role.equals(old.getMemberRole()) && Set.of("accepted","working").contains(old.getMemberStatus()));
            var replacement=next.target(t.slot());
            if (t.equals(replacement)) continue;
            var left=new AgentTaskMemberDTO(); left.setMemberRole(role); left.setMemberStatus("left");
            left.setAssignmentSource(old.getAssignmentSource()); left.setJoinedAt(old.getJoinedAt()); left.setAcceptedAt(old.getAcceptedAt());
            left.setStartedAt(old.getStartedAt()); left.setLastHeartbeatAt(old.getLastHeartbeatAt()); left.setCompletedAt(now);
            check(members.updateByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),agent,old.getVersion(),left)==1);
            var fresh=new AgentTaskMemberDTO(); fresh.setAgentId(replacement.executor().agentId()); fresh.setTaskId(s.taskId());
            fresh.setMemberRole(role); fresh.setMemberStatus("accepted"); fresh.setAssignmentSource(automatic?"auto":"manual");
            fresh.setJoinedAt(now); fresh.setAcceptedAt(now);
            var previous=members.findByTaskAndAgentForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),fresh.getAgentId());
            if (previous==null) check(members.insert(s.tenantId(),s.clientId(),s.ownerJiacn(),fresh)==1);
            else check("left".equals(previous.getMemberStatus()) && members.updateByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),
                    s.taskId(),fresh.getAgentId(),previous.getVersion(),fresh)==1);
        }
        String lead=next.plan().lead().agentId();
        check(db.update("UPDATE agent_task_meta SET assigned_agent_id=?,coordinator_agent_id=?,assigned_at=?,reward_status='running',"
                +"task_version=task_version+1,update_time=? WHERE "+S+" AND BINARY tenant_id=BINARY ? AND BINARY client_id=BINARY ?"
                +" AND BINARY owner_jiacn=BINARY ? AND BINARY task_id=BINARY ? AND task_version=? AND reward_status='blocked' AND collaboration_mode='team'",
                lead,lead,now,now,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),root.getTaskVersion())==1);
    }
}
