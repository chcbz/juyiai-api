package cn.jia.agent.service.impl.team.replacement;

import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.core.TeamCandidates.Pick;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;
import static cn.jia.agent.service.impl.team.core.TeamPlans.*;
import static cn.jia.agent.service.impl.team.replacement.SwapRules.*;

/** Both entry points join the original owner task transaction. No new order, grant reuse or independent wallet transaction. */
@Service
public class TeamReplacement implements DispatchPorts.Swap {
    private final TeamAuthority authority;
    private final TeamPolicy policy;
    private final TeamStore store;
    private final TeamPlans plans;
    private final TeamCandidates candidates;
    private final TeamMaterials materials;
    private final TeamSigning signing;
    private final TeamOperations operations;
    private final DispatchPorts.Replacement graph;
    private final AgentTaskExecutionGrantDao grants;
    private final SwapRows rows;
    public TeamReplacement(TeamAuthority authority,TeamPolicy policy,TeamStore store,TeamPlans plans,
            TeamCandidates candidates,TeamMaterials materials,TeamSigning signing,TeamOperations operations,
            DispatchPorts.Replacement graph,AgentTaskWorkItemDao work,AgentTaskMemberDao members,
            AgentTaskExecutionGrantDao grants,JdbcTemplate jdbc) {
        this.authority=authority; this.policy=policy; this.store=store; this.plans=plans; this.candidates=candidates;
        this.materials=materials; this.signing=signing; this.operations=operations; this.graph=graph; this.grants=grants;
        this.rows=new SwapRows(jdbc,work,members);
    }
    @Override public boolean ready(TeamScope s) { return graph!=null && policy.dispatchEnabled(); }
    private record Checkpoint(Current c,AgentTaskMetaEntity root,SwapRows.Failure failure,TeamPolicy.Rules rules,
                              TeamTemplates.Template template,TeamMaterials.Facts facts) {}
    /** The immutable plan digest commits to the authority digest, not to an unchecked copy of the alternates. */
    private void validateAuthority(Current c) {
        var f=c.frozen(); var s=c.scope(); var r=c.run();
        String source="";
        if (r.changes()>0) {
            source=rows.authoritySource(c);
        } else if ("DELEGATED".equals(f.mode())) {
            var mandate=store.mandate(s,f.mandateId());
            if (mandate==null || !"CONSUMED".equals(mandate.status()) || !f.planId().equals(mandate.planId())
                    || !f.payerUserId().equals(mandate.payer())) throw stale();
            source=mandate.digest();
        }
        if (!f.authorityDigest().equals(TeamPlans.authority(f.payerUserId(),f.catalogueDigest(),f.plan(),
                f.replacementPolicy(),f.alternates(),source))) throw stale();
    }
    private Checkpoint inspect(Current c,AgentTaskMetaEntity root) {
        var s=c.scope(); var r=c.run(); var f=c.frozen(); var p=f.plan();
        check(r.initialized() && !r.paused() && "HELD".equals(r.holdState()) && "blocked".equals(root.getRewardStatus())
                && "FAILED".equals(r.blockedReason()) && authority.pending(s,r.generation()).isEmpty()
                && authority.delivery(s,r.generation()).isEmpty() && TeamPlan.id(store.initializedThread(s,r.planId(),r.generation())));
        authority.active(c);
        validateAuthority(c);
        if (!f.quote().allocationDigest().equals(r.allocationDigest())) throw new TeamFailure("ALLOCATION_STALE");
        var rules=policy.newOrder(s);
        check(rules.templates().contains(p.template()) && p.participants().size()<=rules.maxMembers()
                && p.parallelism()<=rules.maxParallel() && r.changes()<rules.maxChanges()
                && "low".equals(root.getRiskLevel()) && Boolean.FALSE.equals(root.getReviewRequired()));
        var failure=rows.inspect(c);
        var template=TeamTemplates.resolve(p.template(),p.nodes().stream().filter(n->"FINAL".equals(n.kind())).findFirst().orElseThrow().outputs());
        var facts=materials.facts(s,root);
        if (facts.revision()!=f.requirementRevision() || !facts.requirement().equals(f.requirementDigest())
                || !facts.catalogue().equals(f.catalogueDigest()) || !p.equals(template.compile(assignments(f.targets()),p.sources(),p.parallelism()))) throw stale();
        for (var n:p.nodes()) materials.requireInputs(s,p,n.nodeId());
        for (var t:f.targets()) if (!canonical(t).equals(store.target(s,f.planId(),t))) throw stale();
        return new Checkpoint(c,root,failure,rules,template,facts);
    }
    private record Proposal(TeamPlan plan,List<Target> team,List<Access> access,Policy policy,String scopeDigest) {}
    private Proposal propose(Checkpoint cp,List<Pick> requested,boolean automatic) {
        var c=cp.c(); var s=c.scope(); var f=c.frozen(); var p=f.plan();
        check(cp.failure().slots().equals(requested.stream().map(Pick::slot).sorted().toList()));
        // Immutable old targets are not new orders. Lock live identities in one canonical order, never reopen their opt-in.
        var locked=new TreeMap<String,Target>(UTF8);
        for (var t:f.targets()) locked.put(t.executor().agentId(),t);
        var picks=new TreeMap<String,Pick>(UTF8);
        for (var pick:requested) check(!locked.containsKey(pick.agentId()) && picks.put(pick.agentId(),pick)==null);
        var ids=new TreeSet<String>(UTF8); ids.addAll(locked.keySet()); ids.addAll(picks.keySet());
        var team=new TreeMap<String,Target>(); var changes=new ArrayList<Target>();
        for (var agent:ids) {
            var old=locked.get(agent);
            if (old!=null) {
                candidates.inFlight(s,p.template(),old);
                if (!cp.failure().slots().contains(old.slot())) team.put(old.slot(),old);
            } else {
                var one=List.of(picks.get(agent));
                var t=candidates.pool(s,cp.template(),one,0,true).targets(one).getFirst();
                check(f.targets().stream().noneMatch(o->o.executor().bindingId()==t.executor().bindingId()));
                if (automatic) check(authorized(c,t,System.currentTimeMillis()));
                changes.add(t); team.put(t.slot(),t);
            }
        }
        var targets=List.copyOf(team.values()); TeamCandidates.distinct(targets);
        var plan=cp.template().compile(assignments(targets),p.sources(),p.parallelism());
        long now=System.currentTimeMillis();
        var access=access(c,changes,now);
        if (automatic) check(access.isEmpty());
        var policy=successor(c,targets,!access.isEmpty(),cp.rules().maxChanges(),now);
        String scope=digest(List.of("REPLACE",f.planDigest(),f.authorityDigest(),c.run().assignmentRevision(),
                c.run().replacementVersion(),automatic,cp.failure().failed(),access));
        return new Proposal(plan,targets,access,policy,scope);
    }
    private Frozen quote(Checkpoint cp,Proposal proposal,boolean automatic) {
        var f=cp.c().frozen();
        long until=automatic?decimal(f.replacementPolicy(),"expiresAtMs"):Long.MAX_VALUE;
        return plans.quote(cp.c().scope(),f.payerUserId(),cp.facts(),cp.rules(),proposal.plan(),f.mode(),proposal.team(),
                proposal.policy().rules(),proposal.policy().remaining(),f.mandateId(),proposal.scopeDigest(),until);
    }
    private void verify(Checkpoint cp,Proposal proposal,Frozen next) {
        var f=cp.c().frozen(); var q=next.quote();
        if (!next.plan().equals(proposal.plan()) || !next.payerUserId().equals(f.payerUserId())
                || !next.mode().equals(f.mode()) || !next.mandateId().equals(f.mandateId()) || next.taskVersion()!=cp.facts().version()
                || next.requirementRevision()!=f.requirementRevision() || !next.requirementDigest().equals(f.requirementDigest())
                || !next.catalogueDigest().equals(f.catalogueDigest()) || !next.policyRevision().equals(cp.rules().revision())
                || !bindings(next.targets()).equals(bindings(proposal.team())) || !next.replacementPolicy().equals(proposal.policy().rules())
                || !next.alternates().equals(proposal.policy().remaining()) || !next.authorityDigest().equals(TeamPlans.authority(
                    f.payerUserId(),f.catalogueDigest(),proposal.plan(),proposal.policy().rules(),proposal.policy().remaining(),proposal.scopeDigest()))
                || q.expiresAtMs()<=System.currentTimeMillis()) throw stale();
        verifyQuote(q,next.planDigest(),proposal.team().stream().map(Target::member).toList(),cp.rules().feeRevision(),Long.MAX_VALUE,System.currentTimeMillis());
        var projected=new Current(cp.c().scope(),cp.c().run(),next,cp.c().refs());
        var gateway=policy.provider(DispatchPorts.Native.class);
        for (String node:cp.failure().changed()) if (!gateway.eligible(projected,node)) throw new TeamFailure("BUDGET_EXCEEDED");
    }
    private record Preview(String planId,String changeDigest,String disposition,List<Pick> targets) {}
    public Map<String,Object> post(TeamScope s,String payer,String op,String key,Map<String,Object> raw) {
        require("SWAP_PREVIEW".equals(op) || "SWAP_CONFIRM".equals(op));
        var m=parse(op,raw);
        return operations.post(s,payer,op,key,m,(root,id)->{
            var c=authority.current(s,root); var r=c.run();
            if (!payer.equals(c.frozen().payerUserId())) throw missing();
            if (!r.planId().equals(m.get("planId")) || r.generation()!=decimal(m,"generation")
                    || r.controlVersion()!=decimal(m,"controlVersion") || r.assignmentRevision()!=decimal(m,"assignmentRevision")) throw stale();
            var cp=inspect(c,root);
            if ("SWAP_PREVIEW".equals(op)) return preview(cp,TeamCandidates.picks(m,"targets"));
            String changeId=text(m,"changeId"); var json=store.basis(s,r.generation(),"SWAP_PREVIEW",changeId);
            if (json==null) throw stale();
            var saved=read(json,Preview.class);
            if (!saved.changeDigest().equals(m.get("changeDigest"))) throw stale();
            check("CONFIRMABLE".equals(saved.disposition()) && !cp.failure().contribution());
            var next=plans.load(s,saved.planId()); var proposal=propose(cp,saved.targets(),false);
            for (var t:next.targets()) if (!canonical(t).equals(store.target(s,next.planId(),t))) throw stale();
            var hash=commitment(c,next,cp.failure().failed(),proposal.access(),changeId,"CONFIRMABLE");
            if (!saved.changeDigest().equals(hash)) throw stale();
            return new TeamOperations.Result(apply(cp,next,proposal,changeId,hash,id,key,false));
        });
    }
    private TeamOperations.Result preview(Checkpoint cp,List<Pick> requested) {
        var c=cp.c(); var s=c.scope(); var proposal=propose(cp,requested,false);
        var next=quote(cp,proposal,false); var q=next.quote();
        String disposition=disposition(c.frozen().quote(),q,cp.failure().contribution());
        String change=id("change_"); String hash=commitment(c,next,cp.failure().failed(),proposal.access(),change,disposition);
        plans.persist(s,next);
        store.basis(s,c.run().generation(),"SWAP_PREVIEW",change,hash,canonical(new Preview(next.planId(),hash,disposition,requested)),System.currentTimeMillis());
        return new TeamOperations.Result(Map.of("changeId",change,"changeDigest",hash,"expiresAtMs",Long.toString(q.expiresAtMs()),
                "participantsView",views(s,next.plan(),next.targets(),false),"pricing",pricing(q),"totalWen",Long.toString(q.totalWen()),
                "disposition",disposition,"accessChanges",proposal.access()),TeamOperations.guard(next.plan(),next.targets(),next.catalogueDigest()));
    }
    @Override public boolean automatic(Current before,List<String> failed) {
        var r=before.run(); var s=before.scope(); var f=before.frozen();
        if (!r.replacementEnabled() || r.paused() || failed.isEmpty() || !r.initialized()) return false;
        String key=digest(List.of(s,r.assignmentRevision(),digest(failed.stream().sorted().toList()),r.replacementVersion()));
        return authority.locked(s,(root,c)->{
            if (!before.equals(c) || store.operation(s,"SYSTEM","AUTO_SWAP",key)!=null) return false;
            var cp=inspect(c,root);
            if (cp.failure().contribution() || !cp.failure().failed().equals(failed.stream().sorted().toList())
                    || !cp.rules().revision().equals(f.policyRevision())) return false;
            var allowed=new TreeMap<Pick,TeamCandidates.Ranked>();
            for (var t:f.alternates()) {
                if (!cp.failure().slots().contains(t.slot()) || !authorized(c,t,System.currentTimeMillis())) continue;
                var pick=new Pick(t.slot(),t.executor().agentId());
                try {
                    var rank=candidates.pool(s,cp.template(),List.of(pick),0,false).rows().get(pick);
                    if (rank!=null && sameBinding(t,rank.target())) allowed.put(pick,rank);
                } catch (TeamFailure denied) { if (!"NOT_ELIGIBLE".equals(denied.code())) throw denied; }
            }
            var choices=TeamCandidates.search(new TeamCandidates.Pool(allowed,false),cp.failure().slots(),allowed.keySet(),cp.rules().searchBudget());
            if (choices.isEmpty()) return false;
            // quote() publishes a row. From this point any refusal MUST unwind the enclosing task transaction.
            var proposal=propose(cp,TeamCandidates.picks(choices.getFirst().targets()),true);
            var next=quote(cp,proposal,true);
            check("CONFIRMABLE".equals(disposition(f.quote(),next.quote(),false)));
            String change=id("change_"), op=id("op_");
            String hash=commitment(c,next,cp.failure().failed(),proposal.access(),change,"CONFIRMABLE");
            plans.persist(s,next);
            var receipt=apply(cp,next,proposal,change,hash,op,key,true);
            store.receipt(s,"SYSTEM","AUTO_SWAP",key,new TeamStore.Operation(op,hash,canonical(receipt),"{}"),System.currentTimeMillis());
            return true;
        });
    }
    private Map<String,Object> apply(Checkpoint cp,Frozen next,Proposal proposal,String change,String hash,String op,String key,boolean automatic) {
        var c=cp.c(); var r=c.run(); var s=c.scope(); var f=c.frozen();
        check(!cp.failure().contribution() && "CONFIRMABLE".equals(disposition(f.quote(),next.quote(),false)));
        verify(cp,proposal,next);
        graph.replaceGraph(c,next,cp.failure().failed()); // requires original blocked root and active parent
        long now=System.currentTimeMillis(), assignment=Math.incrementExact(r.assignmentRevision());
        check(grants.supersedeActiveForTask(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),now)==1);
        rows.roster(c,next,cp.root(),automatic,now);
        String grant=signing.grant(s,next,assignment,op,key,now);
        var held=policy.billing().reassign(s.billing(),f.payerUserId(),r.allocationRevision(),r.allocationDigest(),next.quote().quoteId(),next.planDigest());
        if (held==null || held.state()!=TeamBilling.State.HELD || !r.reserveTransactionId().equals(held.reserveTransactionId())
                || held.allocationRevision()!=Math.incrementExact(r.allocationRevision()) || held.totalWen()!=f.quote().totalWen()
                || !next.quote().allocationDigest().equals(held.allocationDigest())) throw new TeamFailure("ALLOCATION_STALE");
        now=System.currentTimeMillis();
        if (next.quote().expiresAtMs()<=now || automatic && decimal(f.replacementPolicy(),"expiresAtMs")<=now) throw stale();
        var updated=new Run(next.planId(),Math.incrementExact(r.generation()),assignment,grant,1,Math.incrementExact(r.controlVersion()),
                Math.incrementExact(r.eventVersion()),false,false,Boolean.TRUE.equals(next.replacementPolicy().get("enabled")),
                Math.incrementExact(r.changes()),Math.incrementExact(r.replacementVersion()),r.reserveTransactionId(),held.allocationRevision(),
                held.allocationDigest(),"HELD","INITIALIZING",now);
        var audit=Map.of("from",r.planId(),"to",next.planId(),"automatic",automatic,"failed",cp.failure().failed(),"changes",proposal.access(),
                "operationId",op,"priorAllocation",r.allocationDigest(),"allocation",held.allocationDigest(),"reserve",held.reserveTransactionId());
        store.basis(s,r.generation(),"SWAP_COMMITTED",change,hash,canonical(audit),now);
        store.basis(s,updated.generation(),"SWAP_AUTHORITY",next.planId(),next.authorityDigest(),canonical(proposal.scopeDigest()),now);
        authority.advance(s,r,updated,"REPLACED",change);
        store.intent(s,updated,"INIT",next.plan().lead().agentId(),now);
        return Map.of("planId",next.planId(),"generation",Long.toString(updated.generation()),"controlVersion",Long.toString(updated.controlVersion()),
                "assignmentRevision",Long.toString(assignment),"allocationRevision",Long.toString(held.allocationRevision()));
    }
}
