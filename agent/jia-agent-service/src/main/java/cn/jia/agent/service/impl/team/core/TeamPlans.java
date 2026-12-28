package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamCandidates.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;

@Service
public class TeamPlans {
    private final TeamPolicy policy;
    private final TeamStore store;
    public TeamPlans(TeamPolicy policy,TeamStore store) { this.policy=policy; this.store=store; }
    public static String id(String prefix) { return prefix+UUID.randomUUID().toString().replace("-",""); }
    public static Map<String,String> assignments(List<Target> team) {
        var result=new TreeMap<String,String>();
        for (var t:team) if (result.put(t.slot(),t.executor().agentId())!=null) throw invalid();
        return result;
    }
    public static List<Map<String,String>> roster(TeamPlan plan) {
        return plan.participants().stream().map(p->Map.of("slot",p.slot(),"agentId",p.agentId())).toList();
    }
    public static List<Map<String,Object>> views(TeamScope s,TeamPlan plan,List<Target> targets,boolean template) {
        return targets.stream().map(t->{
            var labels=new TreeSet<String>();
            var edges=new ArrayList<Map<String,String>>();
            for (var n:plan.nodes()) {
                if (n.slot().equals(t.slot())) labels.addAll(n.sources());
                for (var edge:n.upstream()) if (n.slot().equals(t.slot()) || plan.node(edge.nodeId()).slot().equals(t.slot()))
                    edges.add(Map.of("fromNodeId",edge.nodeId(),"port",edge.port(),"toNodeId",n.nodeId()));
            }
            Map<String,Object> view=new LinkedHashMap<>();
            if (template) view.put("template",plan.template());
            view.put("slot",t.slot()); view.put("agentId",t.executor().agentId()); view.put("name",t.name());
            view.put("ownedByMe",s.ownerJiacn().equals(t.executor().ownerJiacn()));
            view.put("inputLabels",List.copyOf(labels)); view.put("handoffs",edges);
            return view;
        }).toList();
    }
    /** Exclude mutable display metadata and ranking from both commitments. */
    public static List<Map<String,Object>> bindings(List<Target> targets) {
        return targets.stream().map(t->Map.<String,Object>of("slot",t.slot(),"agentId",t.executor().agentId(),
                "tenant",t.executor().tenantId(),"client",t.executor().clientId(),"executorOwner",t.executor().ownerJiacn(),
                "bindingId",Long.toString(t.executor().bindingId()),"policyRevision",Long.toString(t.policyRevision()),
                "capabilityRevision",t.capabilityRevision(),"routeDigest",t.routeDigest(),"recruiter",t.recruiter())).toList();
    }
    public static void replacement(TeamTemplates.Template t,Map<String,Object> p,TeamPolicy.Rules rules,boolean delegated,long now) {
        var locked=names(p,"lockedSlots");
        require(t.slots().containsAll(locked));
        if (Boolean.TRUE.equals(p.get("enabled"))) {
            require(decimal(p,"expiresAtMs")>now && (int)p.get("maxChanges")<=rules.maxChanges());
            for (var alt:picks(p,"alternates")) require(t.slots().contains(alt.slot()) && !locked.contains(alt.slot())
                    && !(delegated && t.lead().equals(alt.slot())));
        }
    }
    private static String planDigest(TeamScope s,long version,long revision,String requirement,TeamPlan plan,
                                     String binding,String policy,String mode,String authority) {
        return digest(Map.of("schema","team-2","scopeRef",digest(s),"taskVersion",Long.toString(version),
                "requirementRevision",Long.toString(revision),"requirementDigest",requirement,"plan",plan,
                "bindingSetDigest",binding,"policyRevision",policy,"mode",mode,"authorityDigest",authority));
    }
    public static String bindingDigest(TeamPlan plan,List<Target> targets) {
        return digest(Map.of("bindings",bindings(targets),"participants",plan.participants(),"nodes",plan.nodes(),"sources",plan.sources()));
    }
    public static String authority(String payer,String catalogue,TeamPlan plan,Map<String,Object> replacement,List<Target> alternates,String mandate) {
        return digest(Map.of("payer",payer,"catalogue",catalogue,"replacementPolicy",replacement,"alternates",bindings(alternates),
                "participants",plan.participants(),"nodes",plan.nodes(),"sources",plan.sources(),"mandate",mandate));
    }
    /** Matches arrive quality descending / queue ascending. Compare complete prices only inside
     * the best affordable quality band. Never sign a partially searched mandate. */
    public static Frozen choose(List<Match> ranked,long ceiling,java.util.function.Function<Match,Frozen> quote) {
        Frozen best=null;
        long quality=0;
        int evaluated=0;
        for (var match:ranked) {
            if (best!=null && match.quality()!=quality) break;
            if (++evaluated>32) throw new TeamFailure("TEAM_LIMIT");
            var candidate=quote.apply(match);
            if (candidate.quote().totalWen()>ceiling) continue;
            if (best==null || candidate.quote().totalWen()<best.quote().totalWen()) {
                best=candidate; quality=match.quality();
            }
        }
        if (best==null) throw new TeamFailure(ranked.isEmpty()?"NOT_ELIGIBLE":"BUDGET_EXCEEDED");
        return best;
    }
    public Frozen quote(TeamScope s,String payer,TeamMaterials.Facts facts,TeamPolicy.Rules rules,TeamPlan plan,String mode,
                        List<Target> targets,Map<String,Object> replacement,List<Target> alternates,String mandateId,String scopeDigest,long deadline) {
        return priced(s,payer,facts,rules,plan,mode,targets,replacement,alternates,mandateId,scopeDigest,deadline,null);
    }
    /** Only the new seats need a new offer. Never derive the base allocation from a browser payload. */
    public Frozen quoteReplacement(Current current,TeamMaterials.Facts facts,TeamPolicy.Rules rules,TeamPlan plan,
                                   List<Target> targets,Map<String,Object> replacement,List<Target> alternates,String scopeDigest,long deadline) {
        var f=current.frozen(); var run=current.run();
        if (!"HELD".equals(run.holdState()) || run.allocationRevision()<=0 || !run.planId().equals(f.planId())
                || !f.quote().allocationDigest().equals(run.allocationDigest()) || !plan.template().equals(f.plan().template())) throw stale();
        var next=priced(current.scope(),f.payerUserId(),facts,rules,plan,f.mode(),targets,replacement,alternates,
                f.mandateId(),scopeDigest,deadline,run);
        for (var previous:f.quote().lines()) {
            if (next.target(previous.member().slot()).member().equals(previous.member()) && !next.quote().lines().contains(previous))
                throw new TeamFailure("ALLOCATION_STALE");
        }
        return next;
    }
    private Frozen priced(TeamScope s,String payer,TeamMaterials.Facts facts,TeamPolicy.Rules rules,TeamPlan plan,String mode,
                          List<Target> targets,Map<String,Object> replacement,List<Target> alternates,String mandateId,
                          String scopeDigest,long deadline,Run held) {
        distinct(targets);
        String binding=bindingDigest(plan,targets);
        String authority=authority(payer,facts.catalogue(),plan,replacement,alternates,scopeDigest);
        String digest=planDigest(s,facts.version(),facts.revision(),facts.requirement(),plan,binding,rules.revision(),mode,authority);
        long limit=Math.min(deadline,System.currentTimeMillis()+rules.quoteSeconds()*1000L);
        var members=targets.stream().map(Target::member).toList();
        var quote=held==null ? policy.billing().quote(s.billing(),payer,plan.template(),digest,members,limit)
                : policy.billing().quoteReplacement(s.billing(),payer,plan.template(),digest,members,limit,
                        held.allocationRevision(),held.allocationDigest());
        verifyQuote(quote,digest,members,rules.feeRevision(),limit,System.currentTimeMillis());
        return new Frozen(id("plan_"),digest,plan,mode,rules.revision(),payer,facts.version(),facts.revision(),facts.requirement(),
                facts.catalogue(),binding,authority,replacement,targets,alternates,quote,mandateId);
    }
    public static void verifyQuote(TeamBilling.Quote q,String digest,List<TeamBilling.Member> expected,String feeRevision,long limit,long now) {
        if (q==null || !TeamPlan.id(q.quoteId()) || !digest.equals(q.planDigest()) || !feeRevision.equals(q.feeRevision())
                || q.expiresAtMs()>limit || q.expiresAtMs()<=now || q.totalWen()<=0 || q.feeBps()<0 || q.feeBps()>9999
                || q.allocationDigest()==null || !q.allocationDigest().matches("[0-9a-f]{64}")
                || !expected.equals(q.lines().stream().map(TeamBilling.Line::member).toList())) throw new TeamFailure("HOLD_UNAVAILABLE");
        long total=0,fees=0;
        for (var line:q.lines()) {
            if (!TeamPlan.id(line.offerId()) || line.grossWen()<1 || line.feeWen()<0 || line.netWen()<1
                    || line.grossWen()-line.feeWen()!=line.netWen()
                    || line.feeWen()!=line.grossWen()/10000*q.feeBps() + line.grossWen()%10000*q.feeBps()/10000) throw unavailable();
            total=Math.addExact(total,line.grossWen()); fees=Math.addExact(fees,line.feeWen());
        }
        if (total!=q.totalWen() || fees!=q.totalFeeWen()) throw unavailable();
    }
    public void persist(TeamScope s,Frozen f) {
        store.plan(s,f,canonical(f),System.currentTimeMillis());
        for (var t:f.targets()) store.target(s,f.planId(),t,canonical(t));
    }
    public Frozen load(TeamScope s,String planId) {
        String raw=store.plan(s,planId);
        if (raw==null) throw stale();
        var f=read(raw,Frozen.class);
        f.plan().validate();
        if (!planId.equals(f.planId()) || !f.quote().planDigest().equals(f.planDigest())
                || !f.bindingSetDigest().equals(bindingDigest(f.plan(),f.targets()))
                || !f.planDigest().equals(planDigest(s,f.taskVersion(),f.requirementRevision(),f.requirementDigest(),f.plan(),
                f.bindingSetDigest(),f.policyRevision(),f.mode(),f.authorityDigest()))) throw stale();
        return f;
    }
    public static Map<String,Object> pricing(TeamBilling.Quote q) {
        return Map.of("feeRevision",q.feeRevision(),"feeBps",q.feeBps(),"totalFeeWen",Long.toString(q.totalFeeWen()),
                "lines",q.lines().stream().map(l->Map.of("slot",l.member().slot(),"agentId",l.member().agentId(),"offerId",l.offerId(),
                        "grossWen",Long.toString(l.grossWen()),"feeWen",Long.toString(l.feeWen()),"netWen",Long.toString(l.netWen()))).toList());
    }
    public static Map<String,Object> display(TeamScope s,Frozen f) {
        var out=new LinkedHashMap<String,Object>();
        out.put("planId",f.planId()); out.put("plan",f.plan()); out.put("planDigest",f.planDigest());
        out.put("participantsView",views(s,f.plan(),f.targets(),false)); out.put("pricing",pricing(f.quote()));
        out.put("totalWen",Long.toString(f.quote().totalWen())); out.put("replacementPolicy",f.replacementPolicy());
        return out;
    }
}
