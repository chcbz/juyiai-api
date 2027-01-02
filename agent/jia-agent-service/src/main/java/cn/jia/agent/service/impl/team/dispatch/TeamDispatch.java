package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;

/** Graph changes are atomic with their original authenticated operation; never dispatch from the request. */
@Service
public class TeamDispatch implements TeamPorts.Dispatch, Replacement {
    private final TeamAuthority authority;
    private final TeamPolicy policy;
    private final TeamStore store;
    private final DispatchStore rows;
    private final DispatchWork work;
    private final TeamCandidates candidates;
    private final TeamMaterials materials;
    private final ObjectProvider<TeamDispatchJob> jobs;
    public TeamDispatch(TeamAuthority authority,TeamPolicy policy,TeamStore store,DispatchStore rows,DispatchWork work,
                        TeamCandidates candidates,TeamMaterials materials,ObjectProvider<TeamDispatchJob> jobs) {
        this.authority=authority; this.policy=policy; this.store=store; this.rows=rows; this.work=work;
        this.candidates=candidates; this.materials=materials; this.jobs=jobs;
    }
    @Override public boolean ready(TeamScope scope) {
        var job=jobs.getIfUnique();
        return policy.dispatchEnabled() && job!=null && job.ready(scope)
                && policy.provider(Native.class)!=null && policy.provider(Close.class)!=null && policy.provider(Swap.class)!=null;
    }
    @Override public boolean recoverable(Current before) {
        return authority.locked(before.scope(),(root,c)->{
            try {
                validate(before,c,root,false);
                var g=work.graph(c);
                check(c,g,g.failed(),false,c.frozen());
                return true;
            } catch (TeamFailure denied) { return false; }
        });
    }
    @Override public void recover(Current c,List<String> failed) { rebase(c,c.frozen(),failed,null,false); }
    @Override public void revise(Current c,TeamAccess.Revision action) { rebase(c,c.frozen(),action.targetNodeIds(),action,false); }
    @Override public void replaceGraph(Current c,Frozen successor,List<String> failed) { rebase(c,successor,failed,null,true); }

    private void validate(Current expected,Current c,AgentTaskMetaEntity root,boolean revision) {
        var r=c.run();
        if (!c.equals(expected) || !r.initialized() || !(revision?"reviewing":"blocked").equals(root.getRewardStatus())
                || !revision && (r.paused() || !policy.dispatchEnabled()) || authority.pending(c.scope(),r.generation()).isPresent()
                || authority.delivery(c.scope(),r.generation()).isPresent()!=revision) throw stale();
        authority.active(c);
    }
    private Set<String> check(Current c,DispatchGraph g,List<String> targets,boolean revision,Frozen next) {
        var s=c.scope(); var plan=c.frozen().plan();
        if (targets.isEmpty() || !revision && !g.failed().equals(targets.stream().sorted().toList())
                || !rows.active(s).isEmpty()) throw stale();
        var changed=DispatchGraph.closure(plan,targets);
        if (!g.drained(changed,revision)) throw stale();
        if (g.size+changed.size()>500 || revision && rows.revisions(s)>=2) throw new TeamFailure("TEAM_LIMIT");
        boolean samePlan=next.planId().equals(c.run().planId());
        if (samePlan) authority.requireRoster(c);
        else {
            // SWAP installs its new members only after preparing the successor graph.
            for (var t:next.targets().stream().sorted(Comparator.comparing(v->v.executor().agentId(),TeamJson.UTF8)).toList()) {
                candidates.inFlight(s,plan.template(),t);
            }
        }
        for (var n:plan.nodes()) {
            materials.requireInputs(s,plan,n.nodeId());
            if (!changed.contains(n.nodeId()) && !c.frozen().target(n.slot()).equals(next.target(n.slot()))) throw stale();
        }
        // Replacement preflight is by SWAP against the new actor, never the failed old one.
        if (samePlan) {
            var gateway=policy.provider(Native.class);
            for (String node:changed) if (!gateway.eligible(c,node)) throw new TeamFailure("BUDGET_EXCEEDED");
        }
        return changed;
    }
    private void rebase(Current before,Frozen next,List<String> targets,TeamAccess.Revision action,boolean swap) {
        var s=before.scope();
        authority.locked(s,(root,c)->{
            boolean revision=action!=null;
            validate(before,c,root,revision);
            var r=c.run(); var plan=c.frozen().plan();
            if (swap && (next.planId().equals(r.planId()) || !plan.nodes().equals(next.plan().nodes())
                    || !plan.template().equals(next.plan().template()) || !plan.sources().equals(next.plan().sources())
                    || !next.requirementDigest().equals(c.frozen().requirementDigest()))) throw stale();
            var graph=work.graph(c);
            var changed=check(c,graph,targets,revision,next);
            long generation=Math.incrementExact(r.generation());
            var close=policy.provider(Close.class);
            if (revision) {
                if (!r.planId().equals(action.planId()) || r.generation()!=action.generation() || r.controlVersion()!=action.controlVersion()
                        || authority.delivery(s,r.generation()).filter(action.deliveryRef()::equals).isEmpty()) throw stale();
                var sink=plan.nodes().stream().filter(n->"FINAL".equals(n.kind())).findFirst().orElseThrow();
                var template=TeamTemplates.resolve(plan.template(),sink.outputs());
                var ports=targets.stream().flatMap(id->template.impact(id).stream()).distinct().sorted().toList();
                close.revise(c,action,generation,ports);
                graph=work.graph(c);
                if (!"ready".equals(graph.items.get(sink.nodeId()).getStatus())) throw unavailable();
                store.basis(s,generation,"REVISION_ROUND",action.deliveryRef().deliveryId(),TeamJson.digest(action),
                        TeamJson.canonical(ports),System.currentTimeMillis());
            } else close.carry(c,generation,List.copyOf(changed));
            build(c,graph,changed,next,generation);
            if (!swap) advance(root,c,generation);
            return null;
        });
    }
    private void build(Current c,DispatchGraph g,Set<String> changed,Frozen next,long generation) {
        var s=c.scope(); var ids=new TreeMap<String,String>();
        for (var ref:c.refs()) ids.put(ref.nodeId(),changed.contains(ref.nodeId())?TeamPlans.id("tw_"):ref.workItemId());
        for (var n:next.plan().nodes()) {
            String id=n.nodeId(); var old=c.ref(id);
            if (changed.contains(id)) {
                var w=g.items.get(id);
                if (!Set.of("completed","failed").contains(w.getStatus())) {
                    if (!Set.of("ready","pending").contains(w.getStatus())) throw stale();
                    work.finish(s,w,"cancelled",false);
                }
                work.create(s,next,n,ids);
                store.ref(s,generation,new NodeRef(id,ids.get(id),"",0));
            } else {
                long source=old.reusedFromGeneration()==0?c.run().generation():old.reusedFromGeneration();
                store.ref(s,generation,new NodeRef(id,old.workItemId(),old.adoptedVersion(),source));
            }
        }
    }
    private void advance(AgentTaskMetaEntity root,Current c,long generation) {
        var s=c.scope(); var r=c.run(); long now=System.currentTimeMillis();
        var next=new Run(r.planId(),generation,r.assignmentRevision(),r.grantId(),r.grantVersion(),Math.incrementExact(r.controlVersion()),
                Math.incrementExact(r.eventVersion()),r.paused(),true,r.replacementEnabled(),r.changes(),r.replacementVersion(),
                r.reserveTransactionId(),r.allocationRevision(),r.allocationDigest(),r.holdState(),"",now);
        String thread=store.ownerThread(s);
        if (!TeamPlan.id(thread)) throw unavailable();
        work.status(s,root,"running");
        authority.advance(s,r,next,"REBASED",next.planId());
        store.intent(s,next,"INIT",thread,now);
        store.initialize(s,next.planId(),generation,thread,now);
    }
}
