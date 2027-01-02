package cn.jia.agent.service.impl.team.close;

import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.AgentIdentityService;
import cn.jia.agent.service.impl.AgentServiceImpl.AgentBizException;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.team.TeamJson.*;
import static cn.jia.agent.service.impl.team.close.CloseProof.sink;
import static cn.jia.agent.service.impl.team.close.CloseRows.check;

/** Single team closure boundary. All mutations join the Agent task transaction, including Chat and Economy. */
@Service
public class TeamClose implements DispatchPorts.Close, TeamExchange.Projection, TeamReview {
    private static final String ACCEPT="TEAM_ACCEPT";
    private final TeamAuthority authority;
    private final TeamPolicy policy;
    private final AgentTaskMemberDao members;
    private final AgentTaskExecutionGrantDao grants;
    private final AgentIdentityService identities;
    private final TaskExecutionClosureDao closure;
    private final ObjectProvider<TeamExchange.Gateway> gateway;
    private final ObjectProvider<TeamReview.Thread> thread;
    private final CloseRows rows;
    private final CloseDelivery deliveries;
    private final CloseInputs inputs;
    public TeamClose(TeamAuthority authority,TeamPolicy policy,TeamStore store,JdbcTemplate jdbc,
                     AgentTaskWorkItemDao work,AgentTaskMetaDao roots,AgentTaskMemberDao members,AgentTaskExecutionGrantDao grants,
                     AgentTaskArtifactDao artifacts,AgentTaskFormalDeliveryDao deliveries,AgentIdentityService identities,
                     TaskExecutionClosureDao closure,ObjectProvider<TeamExchange.Gateway> gateway,ObjectProvider<TeamReview.Thread> thread) {
        this.authority=authority; this.policy=policy; this.members=members; this.grants=grants; this.identities=identities;
        this.closure=closure; this.gateway=gateway; this.thread=thread;
        this.rows=new CloseRows(jdbc,store,work,roots);
        this.deliveries=new CloseDelivery(rows,artifacts,deliveries,thread);
        this.inputs=new CloseInputs(rows,authority,this.deliveries);
    }
    @Override public boolean ready(TeamScope scope) { return gateway.getIfUnique()!=null && thread.getIfUnique()!=null; }
    private TeamExchange.Gateway nativeGateway() {
        var value=gateway.getIfUnique(); if (value==null) throw unavailable(); return value;
    }
    private void target(Current c,String node) {
        var r=c.run(); var t=c.frozen().target(c.frozen().plan().node(node).slot());
        check(t.equals(authority.requireTarget(c.scope(),r.planId(),r.generation(),node,c.ref(node).workItemId(),t.executor(),false)));
    }
    @Override public List<TeamExchange.Asset> inputs(Current c,String nodeId) {
        rows.transaction(); target(c,nodeId);
        return inputs.project(c,c.frozen().plan().node(nodeId)).files();
    }
    @Override public boolean askIfNeeded(Current c) {
        rows.transaction();
        return "notice:1".equals(c.frozen().plan().template()) && authority.askIfNeeded(c,inputs::question);
    }
    @Override public void consume(Current before,String execution) {
        rows.transaction();
        authority.locked(before.scope(),(root,c)->{
            check(before.equals(c));
            var s=c.scope(); var r=c.run(); var plan=c.frozen().plan();
            var fence=rows.fence(c,execution);
            var seal=nativeGateway().sealed(c,execution);
            check(seal!=null && execution.equals(seal.executionId()) && seal.workItemId().equals(c.ref(seal.nodeId()).workItemId()));
            var node=plan.node(seal.nodeId()); boolean last="FINAL".equals(node.kind());
            target(c,node.nodeId());
            var w=rows.item(c,node.nodeId(),"running");
            check(w.getAttemptCount()==seal.attemptNo() && w.getLeaseToken()!=null && w.getLeaseUntil()!=null
                    && w.getSubmittedAt()==null && w.getResultArtifactId()==null && w.getCompletedAt()==null);
            if (last) {
                rows.drained(s,execution);
                check(authority.delivery(s,r.generation()).isEmpty() && authority.pending(s,r.generation()).isEmpty()
                        && plan.lead().agentId().equals(w.getAssigneeAgentId()) && node.upstream().size()==plan.nodes().size()-1);
            }
            var projection=inputs.project(c,node);
            try { CloseProof.verify(plan,seal,projection.files(),projection.decisions()); }
            catch (TeamFailure bad) {
                // Only a deterministically malformed result is terminal. Never downgrade an ACL, fence or storage failure.
                if (!"TEAM_INVALID".equals(bad.code())) throw bad;
                rows.consume(c,seal,fence,"REJECTED"); return null;
            }
            rows.consume(c,seal,fence,last?"SUBMITTED":"ADOPTED");
            long now=System.currentTimeMillis();
            if (last) {
                var b=deliveries.submit(c,seal,projection.files(),now);
                rows.update(s,w,"submitted",b.manifest().artifact(),now,null);
                rows.root(s,root,"reviewing",null);
                authority.submitted(s,r.planId(),r.generation(),b.delivery());
                deliveries.link(c,b);
            } else {
                String ref=seal.outputs().getFirst().refId();
                rows.update(s,w,"submitted",ref,now,null);
                rows.update(s,rows.item(c,node.nodeId(),"submitted"),"completed",ref,now,now);
                inputs.adopt(c,seal);
            }
            return null;
        });
    }
    @Override public void revise(Current c,TeamAccess.Revision action,long next,List<String> ports) {
        rows.transaction(); authority.active(c); rows.drained(c.scope(),"");
        var s=c.scope(); var r=c.run();
        check(r.generation()==action.generation() && r.controlVersion()==action.controlVersion() && r.planId().equals(action.planId())
                && authority.delivery(s,r.generation()).filter(action.deliveryRef()::equals).isPresent());
        var batch=deliveries.current(c,action.deliveryRef());
        inputs.revise(c,action,next,ports,batch);
        deliveries.review(s,batch.delivery().deliveryId(),false,"团队定向退改",System.currentTimeMillis());
        rows.update(s,rows.item(c,sink(c.frozen().plan()).nodeId(),"submitted"),"ready",null,null,null);
    }
    @Override public void carry(Current c,long next,List<String> changed) {
        rows.transaction(); authority.active(c); rows.drained(c.scope(),""); inputs.carry(c,next,changed);
    }
    private static void owner(Current c,String payer) {
        if (!c.frozen().payerUserId().equals(payer)) throw missing();
    }
    @Override public Map<String,Object> context(TeamScope s,String payer) {
        return authority.locked(s,(root,c)->{
            owner(c,payer); return deliveries.context(c,root,authority.delivery(s,c.run().generation()));
        });
    }
    @Override public Map<String,Object> results(TeamScope s,String payer,String deliveryId) {
        return authority.locked(s,(root,c)->{
            owner(c,payer);
            var r=c.run();
            boolean accepted="completed".equals(root.getRewardStatus()) && "CAPTURED".equals(r.holdState());
            if (!accepted && !("reviewing".equals(root.getRewardStatus()) && "HELD".equals(r.holdState()))) throw missing();
            var pointer=authority.delivery(s,r.generation()).filter(d->d.deliveryId().equals(deliveryId)).orElseThrow(TeamFailure::missing);
            return deliveries.results(c,pointer,accepted);
        });
    }
    private static void key(String key) { require(key!=null && key.matches("[!-~]{16,100}")); }
    private static Receipt original(TeamStore.Operation op,TeamScope s) {
        if (op==null) throw missing();
        var value=read(op.response(),Receipt.class);
        check(value.operationId().equals(op.id()) && value.taskId().equals(s.taskId()) && "ACCEPTED".equals(value.deliveryState())
                && "COMPLETED".equals(value.taskState())); return value;
    }
    @Override public Receipt receipt(TeamScope s,String payer,String key,String operationId) {
        return authority.locked(s,(root,c)->{
            owner(c,payer); require((key==null)!=(operationId==null));
            if (key!=null) key(key); else require(TeamPlan.id(operationId));
            String k=key==null?rows.operationKey(s,payer,operationId):key;
            return original(rows.store.operation(s,payer,ACCEPT,k),s);
        });
    }
    @Override public Receipt accept(TeamScope s,String payer,String key,Accept a) {
        key(key); require(a!=null);
        return authority.locked(s,(root,c)->{
            owner(c,payer); var r=c.run(); var hash=digest(a);
            var old=rows.store.operation(s,payer,ACCEPT,key);
            if (old!=null) {
                if (!hash.equals(old.hash())) throw new TeamFailure("KEY_REUSED");
                return original(old,s);
            }
            check("reviewing".equals(root.getRewardStatus()) && "HELD".equals(r.holdState()) && root.getTaskVersion()==a.expectedTaskVersion()
                    && r.assignmentRevision()==a.expectedAssignmentRevision() && r.planId().equals(a.planId()));
            if (r.allocationRevision()!=a.allocationRevision() || !r.allocationDigest().equals(a.allocationDigest())
                    || !r.allocationDigest().equals(c.frozen().quote().allocationDigest())) throw new TeamFailure("ALLOCATION_STALE");
            var pointer=authority.delivery(s,r.generation()).orElseThrow(TeamFailure::stale);
            check(pointer.equals(new TeamAccess.Delivery(a.deliveryId(),""+a.expectedDeliveryVersion(),a.batchSha256())));
            var parent=grants.findByGrantForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),r.grantId());
            check(parent!=null && TeamState.PURPOSE.equals(parent.getPolicyRevision()) && r.grantId().equals(parent.getGrantId())
                    && r.assignmentRevision()==parent.getAssignmentRevision() && c.frozen().planDigest().equals(parent.getRequestHash()));
            if ("ACTIVE".equals(parent.getState())) authority.active(c); else check("REVOKED".equals(parent.getState()));
            rows.drained(s,"");
            var team=beneficiaries(c);
            var batch=deliveries.current(c,pointer);
            var last=sink(c.frozen().plan());
            inputs.upstream(c,last);
            var finalWork=rows.item(c,last.nodeId(),"submitted");
            long now=System.currentTimeMillis(); long version=Math.incrementExact(root.getTaskVersion());
            var money=policy.billing().captureSplit(s.billing(),r.allocationRevision(),r.allocationDigest(),a.deliveryId(),a.expectedDeliveryVersion(),a.batchSha256());
            verifyMoney(c,money,TeamBilling.State.CAPTURED);
            deliveries.review(s,a.deliveryId(),true,null,now);
            rows.update(s,finalWork,"completed",batch.manifest().artifact(),finalWork.getSubmittedAt(),now);
            rows.store.adopt(s,r.generation(),last.nodeId(),finalWork.getWorkItemId(),"1");
            rows.root(s,root,"completed",now);
            closure.closeTaskMembers(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),TaskExecutionClosureDao.Outcome.ACCEPTED,a.deliveryId(),version,now);
            for (var member:team) done(s,member,now);
            if ("ACTIVE".equals(parent.getState())) check(grants.revoke(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),
                    r.grantId(),r.grantVersion(),"accepted_"+hash,hash,Math.max(now,parent.getCreatedAt())));
            terminal(c,money,a.deliveryId());
            var receipt=new Receipt(TeamPlans.id("op_"),s.taskId(),a.deliveryId(),"COMPLETED",version,"ACCEPTED",Math.incrementExact(a.expectedDeliveryVersion()));
            rows.store.receipt(s,payer,ACCEPT,key,new TeamStore.Operation(receipt.operationId(),hash,canonical(receipt),"{}"),now);
            return receipt;
        });
    }
    // The signed recipient must still own this binding. New-order switches and runtime liveness are not T5 gates.
    private List<AgentTaskMemberEntity> beneficiaries(Current c) {
        var s=c.scope(); var out=new ArrayList<AgentTaskMemberEntity>();
        var ordered=c.frozen().targets().stream().sorted(Comparator.comparing(t->t.executor().agentId(),UTF8)).toList();
        for (var t:ordered) {
            var e=t.executor();
            check(s.tenantId().equals(e.tenantId()) && s.clientId().equals(e.clientId()) && canonical(t).equals(rows.store.target(s,c.run().planId(),t)));
            try {
                check(List.of(e.agentId()).equals(identities.lockActiveCanonicalAgentIdsInScope(e.tenantId(),e.clientId(),e.ownerJiacn(),List.of(e.agentId()))));
                var current=identities.requireActiveIdentityForBinding(e.tenantId(),e.clientId(),e.ownerJiacn(),e.bindingId(),e.agentId());
                check(current!=null && Objects.equals(current.getBindingId(),e.bindingId()) && e.agentId().equals(current.getCanonicalAgentId())
                        && e.ownerJiacn().equals(current.getOwnerJiacn()) && e.clientId().equals(current.getClientId()) && e.tenantId().equals(current.getTenantId()));
            } catch (AgentBizException lost) { throw stale(); }
        }
        for (var t:ordered) {
            String agent=t.executor().agentId();
            var m=members.findByTaskAndAgentForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),agent);
            check(m!=null && agent.equals(m.getAgentId()) && "working".equals(m.getMemberStatus())); out.add(m);
        }
        return out;
    }
    private void done(TeamScope s,AgentTaskMemberEntity m,long now) {
        var d=new AgentTaskMemberDTO(); d.setTaskId(s.taskId()); d.setAgentId(m.getAgentId()); d.setMemberRole(m.getMemberRole());
        d.setAssignmentSource(m.getAssignmentSource()); d.setMemberStatus("done"); d.setJoinedAt(m.getJoinedAt()); d.setAcceptedAt(m.getAcceptedAt());
        d.setStartedAt(m.getStartedAt()); d.setLastHeartbeatAt(m.getLastHeartbeatAt()); d.setCompletedAt(now); d.setVersion(m.getVersion());
        check(members.updateByVersion(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),m.getAgentId(),m.getVersion(),d)==1);
    }
    private static void verifyMoney(Current c,TeamBilling.Receipt money,TeamBilling.State state) {
        var r=c.run();
        check(money!=null && state==money.state() && r.reserveTransactionId().equals(money.reserveTransactionId())
                && r.allocationRevision()==money.allocationRevision() && r.allocationDigest().equals(money.allocationDigest())
                && money.totalWen()==c.frozen().quote().totalWen() && TeamPlan.id(money.terminalTransactionId()));
    }
    private void terminal(Current c,TeamBilling.Receipt money,String ref) {
        var r=c.run();
        var next=new Run(r.planId(),r.generation(),r.assignmentRevision(),r.grantId(),r.grantVersion(),Math.incrementExact(r.controlVersion()),
                Math.incrementExact(r.eventVersion()),true,r.initialized(),false,r.changes(),r.replacementVersion(),r.reserveTransactionId(),
                r.allocationRevision(),r.allocationDigest(),money.state().name(),"",Long.MAX_VALUE);
        authority.advance(c.scope(),r,next,"CLOSED",ref);
    }
    /** Original /cancel owns member, work, grant, terminal root and membership-set closure. */
    public void cancel(TeamScope s,String payer,AgentTaskMetaEntity root,boolean replay) {
        rows.transaction(); var c=authority.current(s,root); owner(c,payer);
        if (replay) { check("RELEASED".equals(c.run().holdState())); return; }
        check("HELD".equals(c.run().holdState()));
        nativeGateway().cancel(c); rows.drained(s,"");
        if ("reviewing".equals(root.getRewardStatus())) {
            var d=authority.delivery(s,c.run().generation()).orElseThrow(TeamFailure::stale);
            deliveries.review(s,d.deliveryId(),false,"事项已取消",System.currentTimeMillis());
        }
        var money=policy.billing().release(s.billing()); verifyMoney(c,money,TeamBilling.State.RELEASED);
        terminal(c,money,s.taskId());
    }
    public void cancelWork(TeamScope s,AgentTaskWorkItemEntity w) {
        check(TeamState.WORK_TYPE.equals(w.getWorkType()) && s.taskId().equals(w.getTaskId()));
        rows.update(s,w,"cancelled",null,null,null);
    }
}
