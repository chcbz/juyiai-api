package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.dao.*;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.stereotype.Component;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamPlans.id;

@Component
public class DispatchWork {
    private final AgentTaskWorkItemDao work;
    private final AgentTaskMetaDao roots;
    public DispatchWork(AgentTaskWorkItemDao work,AgentTaskMetaDao roots) {
        this.work=work; this.roots=roots;
    }
    DispatchGraph graph(Current c) {
        var s=c.scope();
        return new DispatchGraph(c,work.listByTaskForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),501));
    }
    void status(TeamScope s,AgentTaskMetaEntity root,String status) {
        if (status.equals(root.getRewardStatus())) return;
        if (roots.updateStatusByVersionInOwnerScope(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),
                root.getTaskVersion(),status,root.getStartedAt(),null,null)!=1) throw stale();
    }
    private AgentTaskWorkItemDTO change(AgentTaskWorkItemEntity w,String status) {
        var item=new AgentTaskWorkItemDTO();
        item.setTaskId(w.getTaskId()); item.setWorkItemId(w.getWorkItemId()); item.setTitle(w.getTitle());
        item.setDescription(w.getDescription()); item.setWorkType(w.getWorkType()); item.setRequiredAbilities(w.getRequiredAbilities());
        item.setRequiredItem(w.getRequiredItem()); item.setAssigneeAgentId(w.getAssigneeAgentId());
        item.setStatus(status); item.setPriority(w.getPriority()); item.setDependencyJson(w.getDependencyJson());
        item.setAttemptCount(w.getAttemptCount()); item.setMaxAttempts(w.getMaxAttempts()); item.setVersion(w.getVersion());
        if (w.getResultArtifactId()!=null || w.getCompletedAt()!=null || w.getSubmittedAt()!=null) throw stale();
        return item;
    }
    void unlock(TeamScope s,AgentTaskWorkItemEntity w,long now) {
        if (work.readyPendingByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),w.getWorkItemId(),
                w.getVersion(),now,change(w,"ready"))!=1) throw stale();
    }
    DispatchPorts.Claim claim(TeamScope s,String node,AgentTaskWorkItemEntity w,long until) {
        if (!"ready".equals(w.getStatus()) || w.getAttemptCount()>=w.getMaxAttempts()) throw stale();
        var item=change(w,"claimed");
        item.setLeaseToken(id("tl_")); item.setLeaseUntil(until); item.setAttemptCount(Math.incrementExact(w.getAttemptCount()));
        if (work.claimReadyByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),w.getWorkItemId(),
                w.getAssigneeAgentId(),w.getVersion(),item)!=1) throw stale();
        return new DispatchPorts.Claim(node,w.getWorkItemId(),item.getAttemptCount(),id("te_"),id("tr_"),until);
    }
    void finish(TeamScope s,AgentTaskWorkItemEntity w,String status,boolean withdrawn) {
        var item=change(w,status);
        // Pre-call withdrawals consume a unique sequence number, not a technical retry.
        if (withdrawn) item.setMaxAttempts(Math.incrementExact(w.getMaxAttempts()));
        if (work.updateByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),w.getWorkItemId(),w.getVersion(),item)!=1) throw stale();
    }
    void create(TeamScope s,Frozen f,TeamPlan.Node n,Map<String,String> ids) {
        var item=new AgentTaskWorkItemDTO();
        item.setTaskId(s.taskId()); item.setWorkItemId(ids.get(n.nodeId())); item.setTitle(n.nodeId());
        item.setWorkType(TeamState.WORK_TYPE); item.setRequiredItem(true); item.setStatus("pending");
        item.setPriority(0); item.setAttemptCount(0); item.setMaxAttempts(3);
        item.setAssigneeAgentId(f.target(n.slot()).executor().agentId());
        item.setDependencyJson(TeamJson.canonical(n.upstream().stream().map(e->ids.get(e.nodeId())).distinct().sorted().toList()));
        if (work.insert(s.tenantId(),s.clientId(),s.ownerJiacn(),item)!=1) throw stale();
    }
}
