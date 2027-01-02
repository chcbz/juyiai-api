package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.AgentTaskExecutionGrantEntity;
import cn.jia.agent.entity.AgentTaskMemberEntity;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.exception.AgentTaskCollaborationException;
import cn.jia.agent.service.AgentTaskEventAfterCommitPublisher;
import cn.jia.agent.service.AgentTaskMutationTransaction;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.function.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.team.TeamJson.*;

/** Common transaction and live authorization boundary; no fallback to a human or a lead credential. */
@Service
public class TeamAuthority implements TeamAccess {
    private final AgentTaskMutationTransaction transactions;
    private final TeamStore store;
    private final TeamPlans plans;
    private final TeamCandidates candidates;
    private final TeamPolicy policy;
    private final TeamMaterials materials;
    private final AgentTaskExecutionGrantDao grants;
    private final AgentTaskWorkItemDao work;
    private final AgentTaskMemberDao members;
    public TeamAuthority(AgentTaskMutationTransaction transactions,TeamStore store,TeamPlans plans,TeamCandidates candidates,
                         TeamPolicy policy,TeamMaterials materials,AgentTaskExecutionGrantDao grants,AgentTaskWorkItemDao work,AgentTaskMemberDao members) {
        this.transactions=transactions; this.store=store; this.plans=plans; this.candidates=candidates;
        this.policy=policy; this.materials=materials; this.grants=grants; this.work=work; this.members=members;
    }
    public <T> T root(TeamScope s,Function<AgentTaskMetaEntity,T> action) {
        try {
            return transactions.executeWithLockedTaskRootInOwnerScope(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),action::apply);
        } catch (AgentTaskCollaborationException failure) {
            if (failure.getReason()==AgentTaskCollaborationException.Reason.NOT_FOUND || failure.getReason()==AgentTaskCollaborationException.Reason.FORBIDDEN) throw missing();
            throw failure;
        }
    }
    @Override public boolean marked(TeamScope s) { return store.marked(s); }
    public Current current(TeamScope s,AgentTaskMetaEntity root) {
        Run run=store.run(s);
        if (run==null) { if (marked(s)) throw unavailable(); throw missing(); }
        var frozen=plans.load(s,run.planId());
        var refs=store.refs(s,run.generation());
        if (!"team".equals(root.getCollaborationMode()) || !marked(s) || !run.grantId().startsWith(TeamState.GRANT_PREFIX)
                || !frozen.plan().lead().agentId().equals(root.getCoordinatorAgentId()) || !root.getCoordinatorAgentId().equals(root.getAssignedAgentId())
                || !refs.stream().map(NodeRef::nodeId).toList().equals(frozen.plan().nodes().stream().map(TeamPlan.Node::nodeId).toList())) throw unavailable();
        return new Current(s,run,frozen,refs);
    }
    @Override public <T> T locked(TeamScope s,BiFunction<AgentTaskMetaEntity,Current,T> action) {
        return root(s,r->action.apply(r,current(s,r)));
    }
    public void active(Current c) {
        if (!"ACTIVE".equals(signedParent(c).getState())) throw stale();
    }
    /** T5 may close a submitted delivery after revocation, but cannot inherit a different grant. */
    public AgentTaskExecutionGrantEntity signedParent(Current c) {
        var s=c.scope(); var r=c.run(); var lead=c.frozen().target(c.frozen().plan().lead().slot());
        var parent=grants.findByGrantForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),r.grantId());
        if (parent==null) throw stale();
        long expectedVersion=switch (parent.getState()) {
            case "ACTIVE" -> r.grantVersion();
            case "REVOKED" -> Math.incrementExact(r.grantVersion());
            case null, default -> throw stale();
        };
        if (!"HELD".equals(r.holdState())
                || !TeamState.PURPOSE.equals(parent.getPolicyRevision()) || !TeamState.PURPOSE.equals(parent.getPermittedToolPolicyRef())
                || !s.tenantId().equals(parent.getTenantId()) || !s.clientId().equals(parent.getClientId())
                || !s.ownerJiacn().equals(parent.getOwnerJiacn()) || !s.taskId().equals(parent.getTaskId())
                || !Objects.equals(c.frozen().requirementRevision(),parent.getRequirementRevision())
                || !"[]".equals(parent.getInputScopeJson()) || !"[]".equals(parent.getPermittedOperationsJson())
                || !r.grantId().equals(parent.getGrantId()) || !Objects.equals(expectedVersion,parent.getGrantVersion())
                || !Objects.equals(r.assignmentRevision(),parent.getAssignmentRevision()) || !c.frozen().planDigest().equals(parent.getRequestHash())
                || !lead.executor().agentId().equals(parent.getTargetAgentId()) || !lead.executor().ownerJiacn().equals(parent.getExecutorOwnerJiacn())
                || !Objects.equals(lead.executor().bindingId(),parent.getExecutorBindingId())) throw stale();
        return parent;
    }
    @Override public Target requireTarget(TeamScope s,String planId,long generation,String nodeId,String workItemId,Executor actor,boolean newStart) {
        return locked(s,(root,c)->{
            var r=c.run();
            if (!r.initialized() || !planId.equals(r.planId()) || generation!=r.generation()
                    || !Set.of("assigned","running","blocked").contains(root.getRewardStatus())
                    || newStart && (r.paused() || !policy.dispatchEnabled())) throw stale();
            active(c);
            var ref=c.refs().stream().filter(n->n.nodeId().equals(nodeId) && n.workItemId().equals(workItemId)).findFirst().orElseThrow(TeamFailure::stale);
            var plan=c.frozen().plan(); var node=plan.node(nodeId); var target=c.frozen().target(node.slot());
            if (!target.executor().equals(actor) || ref.reusedFromGeneration()!=0 || !ref.adoptedVersion().isEmpty()) throw stale();
            requireParticipants(c,node);
            var item=work.findByTaskAndWorkItemId(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),workItemId);
            if (item==null
                    || !s.taskId().equals(item.getTaskId()) || !s.ownerJiacn().equals(item.getOwnerJiacn()) || !workItemId.equals(item.getWorkItemId())
                    || !s.clientId().equals(item.getClientId()) || !s.tenantId().equals(item.getTenantId())
                    || !TeamState.WORK_TYPE.equals(item.getWorkType()) || !actor.agentId().equals(item.getAssigneeAgentId())
                    || !Set.of("ready","claimed","running","submitted").contains(item.getStatus())) throw stale();
            if (pending(s,generation).filter(q->q.affectedNodeIds().contains(nodeId)).isPresent()) throw stale();
            requireUpstream(c,node);
            var expected=node.upstream().stream().map(e->c.ref(e.nodeId()).workItemId()).distinct().sorted().toList();
            if (!expected.equals(Arrays.asList(read(item.getDependencyJson(),String[].class)))) throw stale();
            materials.requireInputs(s,plan,nodeId);
            return target;
        });
    }
    /** Adoption proves completion, not continuing authority. Lock only this branch, in signing order. */
    private void requireParticipants(Current c,TeamPlan.Node node) {
        var plan=c.frozen().plan();
        var slots=new HashSet<String>(); var seen=new HashSet<String>();
        var pending=new ArrayDeque<TeamPlan.Node>(); pending.add(node);
        while (!pending.isEmpty()) {
            var source=pending.remove();
            if (!seen.add(source.nodeId())) continue;
            slots.add(source.slot());
            for (var edge:source.upstream()) pending.add(plan.node(edge.nodeId()));
        }
        requireParticipants(c,slots.stream().map(c.frozen()::target).toList());
    }
    /** Under the task lock, a new generation of the same plan retains every signed slot. */
    public void requireRoster(Current c) {
        requireParticipants(c,c.frozen().targets());
    }
    private static List<Target> signingOrder(List<Target> targets) {
        return targets.stream().sorted(Comparator.comparing(t->t.executor().agentId(),UTF8)).toList();
    }
    private void requireParticipants(Current c,List<Target> targets) {
        for (var target:signingOrder(targets)) {
            requireSignedTarget(c,target);
            candidates.inFlight(c.scope(),c.frozen().plan().template(),target);
            var status=lockMember(c,target).getMemberStatus();
            if (!"accepted".equals(status) && !"working".equals(status)) throw stale();
        }
    }
    /** No online, capability or new-order check after delivery. Lock all identities before member rows. */
    public List<AgentTaskMemberEntity> beneficiaries(Current c) {
        var ordered=signingOrder(c.frozen().targets());
        for (var target:ordered) {
            requireSignedTarget(c,target);
            candidates.lockBinding(c.scope(),target.executor());
        }
        var result=new ArrayList<AgentTaskMemberEntity>();
        for (var target:ordered) {
            var member=lockMember(c,target);
            if (!"working".equals(member.getMemberStatus())) throw stale();
            result.add(member);
        }
        return result;
    }
    private void requireSignedTarget(Current c,Target target) {
        if (!canonical(target).equals(store.target(c.scope(),c.run().planId(),target))) throw stale();
    }
    private AgentTaskMemberEntity lockMember(Current c,Target target) {
        var s=c.scope(); var id=target.executor().agentId();
        var member=members.findByTaskAndAgentForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),id);
        String role=c.frozen().plan().lead().slot().equals(target.slot())?"coordinator":"worker";
        if (member==null || !role.equals(member.getMemberRole()) || !id.equals(member.getAgentId())
                || !s.taskId().equals(member.getTaskId()) || !s.ownerJiacn().equals(member.getOwnerJiacn())
                || !s.clientId().equals(member.getClientId()) || !s.tenantId().equals(member.getTenantId())) throw stale();
        return member;
    }
    private void requireUpstream(Current c,TeamPlan.Node node) {
        var s=c.scope();
        for (var id:node.upstream().stream().map(TeamPlan.Edge::nodeId).distinct().toList()) {
            var ref=c.ref(id);
            if (ref.adoptedVersion().isBlank()) throw stale();
            var item=work.findByTaskAndWorkItemId(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),ref.workItemId());
            if (item==null || !TeamState.WORK_TYPE.equals(item.getWorkType()) || !"completed".equals(item.getStatus())) throw stale();
        }
    }
    @Override public void initialized(TeamScope s,String planId,long generation,String grantId,String threadId) {
        require(TeamPlan.id(threadId));
        locked(s,(root,c)->{
            Run r=c.run();
            if (!planId.equals(r.planId()) || generation!=r.generation() || !grantId.equals(r.grantId())) throw stale();
            if (r.initialized()) {
                if (!threadId.equals(store.initializedThread(s,planId,generation))) throw stale();
                return null;
            }
            active(c);
            String existing=store.ownerThread(s);
            if (existing!=null && !existing.equals(threadId)) throw stale();
            var lead=c.frozen().target(c.frozen().plan().lead().slot());
            requireSignedTarget(c,lead);
            candidates.inFlight(s,c.frozen().plan().template(),lead);
            long now=System.currentTimeMillis();
            store.initialize(s,planId,generation,threadId,now);
            advance(s,r,r.controls(r.paused(),true,r.replacementEnabled(),"",now),"READY",threadId);
            return null;
        });
    }
    @org.springframework.beans.factory.annotation.Autowired
    private AgentTaskEventAfterCommitPublisher events;

    public void advance(TeamScope s,Run old,Run next,String kind,String ref) {
        store.advance(s,old.eventVersion(),next);
        store.intent(s,next,kind,ref,System.currentTimeMillis());
        if (events != null) events.enqueue(TeamEventService.channel(s),next.eventVersion());
    }
    @Override public Optional<Question> pending(TeamScope s,long generation) {
        return Optional.ofNullable(store.pendingQuestion(s,generation)).map(json->read(json,Question.class));
    }
    @Override public Optional<Delivery> delivery(TeamScope s,long generation) {
        return Optional.ofNullable(store.delivery(s,generation)).map(json->read(json,Delivery.class));
    }
    @Override public void ask(TeamScope s,String planId,long generation,Question q) {
        locked(s,(root,c)->{
            if (!planId.equals(c.run().planId()) || generation!=c.run().generation()) throw stale();
            return askIfNeeded(c,(current,sink)->Optional.of(q));
        });
    }
    /** Under the root lock. Authorize the actual readers and sources before projecting any field. */
    public boolean askIfNeeded(Current c,BiFunction<Current,TeamPlan.Node,Optional<Question>> project) {
        var s=c.scope(); var r=c.run(); long generation=r.generation();
        active(c);
        if (delivery(s,generation).isPresent() || pending(s,generation).isPresent()) throw stale();
        var sink=requireDecision(c);
        var projected=project.apply(c,sink);
        if (projected.isEmpty()) return false;
        var q=projected.get();
        require(TeamPlan.id(q.questionId()) && q.basisDigest().matches("[a-f0-9]{64}") && !q.fields().isEmpty() && q.fields().size()<=64);
        var ids=new HashSet<String>();
        for (var f:q.fields()) {
            require(TeamPlan.id(f.fieldId()) && ids.add(f.fieldId()) && !f.label().isBlank() && !f.options().isEmpty());
            var options=new HashSet<String>();
            for (var o:f.options()) require(TeamPlan.id(o.optionId()) && options.add(o.optionId()) && !o.label().isBlank());
        }
        if (!q.affectedNodeIds().equals(List.of(sink.nodeId())) || store.asked(s,generation,q.basisDigest())
                || store.basis(s,generation,"QUESTION",q.questionId())!=null) throw stale();
        long now=System.currentTimeMillis();
        store.basis(s,generation,"QUESTION",q.questionId(),q.basisDigest(),canonical(q),now);
        advance(s,r,r.controls(r.paused(),true,r.replacementEnabled(),"QUESTION",now),"QUESTION",q.questionId());
        return true;
    }
    /** Called with the parent grant locked and active, including while new claims are paused. */
    TeamPlan.Node requireDecision(Current c) {
        var s=c.scope();
        if (!c.run().initialized()) throw stale();
        var sink=c.frozen().plan().nodes().stream().filter(n->"FINAL".equals(n.kind())).findFirst().orElseThrow();
        requireParticipants(c,sink);
        requireUpstream(c,sink);
        var item=work.findByTaskAndWorkItemId(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),c.ref(sink.nodeId()).workItemId());
        if (item==null || !TeamState.WORK_TYPE.equals(item.getWorkType()) || !Set.of("pending","ready").contains(item.getStatus())
                || !c.frozen().plan().lead().agentId().equals(item.getAssigneeAgentId())) throw stale();
        return sink;
    }
    /** Neither recovery nor revision may silently change the roster, allocation or original hold. */
    public Run rebased(Current before,List<String> targets) {
        var s=before.scope(); var r=before.run(); var next=store.run(s);
        if (next==null || !r.planId().equals(next.planId()) || next.generation()!=Math.incrementExact(r.generation())
                || next.controlVersion()<=r.controlVersion() || next.eventVersion()<=r.eventVersion()
                || next.assignmentRevision()!=r.assignmentRevision() || !next.reserveTransactionId().equals(r.reserveTransactionId())
                || !next.holdState().equals("HELD") || next.allocationRevision()!=r.allocationRevision()
                || !next.allocationDigest().equals(r.allocationDigest())) throw unavailable();
        var refs=store.refs(s,next.generation());
        if (!before.refs().stream().map(NodeRef::nodeId).toList().equals(refs.stream().map(NodeRef::nodeId).toList())) throw unavailable();
        for (var ref:refs) if (targets.contains(ref.nodeId()) && (ref.reusedFromGeneration()!=0 || !ref.adoptedVersion().isEmpty()
                || before.ref(ref.nodeId()).workItemId().equals(ref.workItemId()))) throw unavailable();
        return next;
    }
    @Override public RevisionReceipt revise(TeamScope s,String payer,String thread,String message,Revision a) {
        require(TeamPlan.id(payer) && TeamPlan.id(thread) && TeamPlan.id(message) && a!=null && TeamPlan.id(a.planId())
                && a.generation()>0 && a.controlVersion()>0 && a.deliveryRef()!=null && !a.targetNodeIds().isEmpty()
                && a.targetNodeIds().size()<=24 && a.targetNodeIds().stream().distinct().count()==a.targetNodeIds().size()
                && a.instruction()!=null && !a.instruction().isBlank() && a.instruction().codePointCount(0,a.instruction().length())<=500);
        return locked(s,(root,c)->{
            if (!c.frozen().payerUserId().equals(payer) || !thread.equals(store.ownerThread(s))) throw missing();
            String action="TEAM_REVISION_V1", hash=digest(List.of(thread,message,a));
            var prior=store.operation(s,payer,action,message);
            if (prior!=null) {
                if (!prior.hash().equals(hash)) throw new TeamFailure("KEY_REUSED");
                return read(prior.response(),RevisionReceipt.class);
            }
            var r=c.run();
            if (!r.initialized() || r.generation()!=a.generation() || r.controlVersion()!=a.controlVersion()
                    || !r.planId().equals(a.planId()) || !"reviewing".equals(root.getRewardStatus())
                    || delivery(s,r.generation()).filter(a.deliveryRef()::equals).isEmpty()) throw stale();
            require(c.refs().stream().map(NodeRef::nodeId).toList().containsAll(a.targetNodeIds()));
            active(c);
            policy.provider(TeamPorts.Dispatch.class).revise(c,a);
            var next=rebased(c,a.targetNodeIds());
            var receipt=new RevisionReceipt(TeamPlans.id("op_"),next.planId(),next.generation(),next.controlVersion());
            store.receipt(s,payer,action,message,new TeamStore.Operation(receipt.operationId(),hash,canonical(receipt),"{}"),System.currentTimeMillis());
            return receipt;
        });
    }
    @Override public void submitted(TeamScope s,String planId,long generation,Delivery d) {
        require(TeamPlan.id(d.deliveryId()) && d.deliveryVersion().matches("[1-9][0-9]{0,18}") && d.batchSha256().matches("[a-f0-9]{64}"));
        locked(s,(root,c)->{
            var r=c.run(); active(c);
            if (!r.initialized() || !planId.equals(r.planId()) || generation!=r.generation() || !"reviewing".equals(root.getRewardStatus())
                    || pending(s,generation).isPresent()) throw stale();
            var sink=c.frozen().plan().nodes().stream().filter(n->"FINAL".equals(n.kind())).findFirst().orElseThrow();
            requireUpstream(c,sink);
            var item=work.findByTaskAndWorkItemId(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),c.ref(sink.nodeId()).workItemId());
            if (item==null || !TeamState.WORK_TYPE.equals(item.getWorkType()) || !"submitted".equals(item.getStatus())) throw stale();
            long now=System.currentTimeMillis();
            store.basis(s,generation,"DELIVERY",d.deliveryId(),d.batchSha256(),canonical(d),now);
            advance(s,r,r.controls(r.paused(),r.initialized(),r.replacementEnabled(),"",now),"SUBMITTED",d.deliveryId());
            return null;
        });
    }
}
