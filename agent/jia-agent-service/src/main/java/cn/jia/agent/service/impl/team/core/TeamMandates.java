package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.dao.impl.team.TeamStore.Mandate;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamCandidates.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamPlans.*;
import static cn.jia.agent.team.TeamJson.*;

/** One authorization, one consuming T1. The planning algorithm sees ranked candidates, never material bytes. */
@Service
public class TeamMandates implements TeamPorts.Recruitment {
    private final TeamStore store;
    private final TeamPolicy policy;
    private final TeamMaterials materials;
    private final TeamCandidates candidates;
    private final TeamAuthority authority;
    private final TeamOperations operations;
    private final TeamPlans plans;
    private final TeamSigning signing;
    public TeamMandates(TeamStore store,TeamPolicy policy,TeamMaterials materials,TeamCandidates candidates,
                        TeamAuthority authority,TeamOperations operations,TeamPlans plans,TeamSigning signing) {
        this.store=store; this.policy=policy; this.materials=materials; this.candidates=candidates;
        this.authority=authority; this.operations=operations; this.plans=plans; this.signing=signing;
    }
    private record Scope(TeamTemplates.Template template,TeamMaterials.Facts facts,TeamPlan example,
                         List<Target> allowed,List<Target> alternates,List<Match> matches,Target lead,String digest) {}
    private static TeamFailure expired() { return new TeamFailure("MANDATE_STALE"); }
    private enum Phase { PREVIEW, AUTHORIZE, CONSUME }
    private Scope resolve(TeamScope s,String payer,AgentTaskMetaEntity root,Map<String,Object> m,TeamPolicy.Rules rules,Phase phase) {
        TeamSigning.open(root);
        long now=System.currentTimeMillis();
        if (decimal(m,"expiresAtMs")<=now || !rules.feeRevision().equals(m.get("feeRevision")) || (int)m.get("maxMembers")>rules.maxMembers()) throw expired();
        // All three published goal sets are disjoint. Reject rather than authorize an unshown template.
        var t=TeamTemplates.resolve(null,names(m,"goals"));
        require(names(m,"templateIds").equals(List.of(t.id())) && t.slots().size()<=(int)m.get("maxMembers")
                && items(m,"allowedCandidates").stream().allMatch(r->t.id().equals(r.get("template"))));
        if (!rules.templates().contains(t.id())) throw expired();
        var allowed=picks(m,"allowedCandidates");
        require(allowed.stream().map(Pick::slot).distinct().toList().equals(t.slots())
                && allowed.stream().filter(p->p.slot().equals(t.lead())).map(Pick::agentId).toList().equals(List.of(text(m,"leadId"))));
        var replacement=map(m.get("replacementPolicy"));
        replacement(t,replacement,rules,true,now);
        var alt=picks(replacement,"alternates"); var all=new ArrayList<>(allowed); all.addAll(alt);
        var pool=phase==Phase.CONSUME ? candidates.lockMandateBindings(s,t,all)
                : candidates.pool(s,t,all,0,phase==Phase.AUTHORIZE);
        var targets=pool.targets(allowed); var alternates=pool.targets(alt);
        var lead=targets.stream().filter(a->a.slot().equals(t.lead())).findFirst().orElseThrow();
        if (!lead.recruiter()) throw new TeamFailure("TEAM_CAPABILITY_REQUIRED");
        var matches=search(pool,t.slots(),allowed,rules.searchBudget()).stream()
                .filter(match->!TeamPreviews.conflicts(match.targets(),alternates)).toList();
        if (matches.isEmpty() || !matches.stream().flatMap(match->match.targets().stream()).toList().containsAll(targets)) throw new TeamFailure("NOT_ELIGIBLE");
        var facts=materials.facts(s,root);
        TeamPlan example=t.compile(assignments(matches.getFirst().targets()),facts.select(m),rules.maxParallel());
        String scope=digest(Map.of("scopeRef",digest(s),"payer",payer,"request",m,"policyRevision",rules.revision(),
                "requirement",facts.requirement(),"catalogue",facts.catalogue(),"allowed",bindings(targets),"alternates",bindings(alternates),
                "nodes",example.nodes(),"parallelism",example.parallelism()));
        return new Scope(t,facts,example,targets,alternates,matches,lead,scope);
    }
    public TeamOperations.Result preview(TeamScope s,String payer,AgentTaskMetaEntity root,Map<String,Object> m) {
        var rules=policy.newOrder(s);
        var scope=resolve(s,payer,root,m,rules,Phase.PREVIEW);
        var all=new ArrayList<>(scope.allowed()); all.addAll(scope.alternates());
        var views=views(s,scope.example(),all,true).stream().sorted(Comparator.comparing((Map<String,Object> row)->text(row,"slot"))
                .thenComparing(row->text(row,"agentId"),UTF8)).toList();
        var guard=new LinkedHashMap<>(TeamOperations.guard(scope.example(),all,scope.facts().catalogue()));
        guard.put("taskVersion",m.get("taskVersion"));
        guard.put("requirementRevision",m.get("requirementRevision"));
        return new TeamOperations.Result(Map.of("scopeDigest",scope.digest(),"policyRevision",rules.revision(),"feeRevision",rules.feeRevision(),
                "candidateViews",views,"maxTotalWen",m.get("maxTotalWen"),"maxMembers",m.get("maxMembers"),"expiresAtMs",m.get("expiresAtMs")),guard);
    }
    public TeamOperations.Result authorize(TeamScope s,String payer,AgentTaskMetaEntity root,Map<String,Object> m) {
        var rules=policy.newOrder(s);
        var old=store.mandate(s,null);
        var body=new LinkedHashMap<>(m); var expected=body.remove("scopeDigest");
        var scope=resolve(s,payer,root,body,rules,Phase.AUTHORIZE);
        if (!scope.digest().equals(expected) || decimal(body,"expiresAtMs")<=System.currentTimeMillis()) throw expired();
        if (old!=null) store.finish(s,old,old.expiresAt()<=System.currentTimeMillis()?"EXPIRED":"SUPERSEDED","","");
        var mandate=new Mandate(id("mandate_"),1,"ACTIVE",payer,scope.digest(),canonical(body),decimal(body,"expiresAtMs"),"","");
        store.authorize(s,mandate);
        return new TeamOperations.Result(view(mandate,mandate.status()));
    }
    // A requirement edit advances the locked task version even when its material catalogue is unchanged.
    static String status(Mandate m,AgentTaskMetaEntity root) {
        if (!"ACTIVE".equals(m.status())) return m.status();
        if (m.expiresAt()<=System.currentTimeMillis()) return "EXPIRED";
        return matchesTask(root,object(m.request())) ? "ACTIVE" : "SUPERSEDED";
    }
    private static boolean matchesTask(AgentTaskMetaEntity root,Map<String,Object> body) {
        return root.getTaskVersion().toString().equals(body.get("taskVersion"));
    }
    public Map<String,Object> get(TeamScope s,String payer,AgentTaskMetaEntity root,String id,Long revokeVersion) {
        var m=store.mandate(s,id);
        if (m==null || !m.payer().equals(payer)) throw missing();
        String current=status(m,root);
        if (revokeVersion!=null && "ACTIVE".equals(m.status())) {
            if (m.version()!=revokeVersion) throw expired();
            store.finish(s,m,"ACTIVE".equals(current)?"REVOKED":current,"","");
            m=store.mandate(s,id);
            current=m.status();
        }
        return view(m,current);
    }
    private static Map<String,Object> view(Mandate m,String status) {
        var data=new LinkedHashMap<String,Object>();
        data.put("mandateId",m.id()); data.put("mandateVersion",Long.toString(m.version()));
        data.put("status",status);
        data.put("expiresAtMs",Long.toString(m.expiresAt()));
        if (m.status().equals("CONSUMED")) { data.put("planId",m.planId()); data.put("operationId",m.operationId()); }
        return data;
    }
    @Override public Map<String,Object> propose(TeamScope s,Executor authenticated,Proposal proposal) {
        require(authenticated!=null && proposal!=null && TeamPlan.id(proposal.mandateId()));
        return consume(s,proposal.mandateId(),proposal.mandateVersion(),authenticated,proposal);
    }
    @Override public Map<String,Object> recruit(TeamScope s,String mandateId,long version) {
        require(TeamPlan.id(mandateId));
        return consume(s,mandateId,version,null,null);
    }
    private Map<String,Object> consume(TeamScope s,String mandateId,long version,Executor actor,Proposal proposal) {
        return authority.root(s,root->{
            String key=digest(List.of(mandateId,Long.toString(version)));
            var m=store.mandate(s,mandateId);
            if (m==null) throw missing();
            var old=store.operation(s,m.payer(),"PROPOSE",key);
            String hash=digest(proposal==null ? List.of("AUTO",key) : List.of(actor,proposal));
            if (old!=null) {
                if (!old.hash().equals(hash)) throw new TeamFailure("KEY_REUSED");
                return object(old.response());
            }
            if (!m.status().equals("ACTIVE") || m.version()!=version || m.expiresAt()<=System.currentTimeMillis()) throw expired();
            var body=object(m.request());
            if (!matchesTask(root,body) || m.expiresAt()!=decimal(body,"expiresAtMs")) throw expired();
            var rules=policy.newOrder(s);
            var scope=resolve(s,m.payer(),root,body,rules,Phase.CONSUME);
            if (!m.digest().equals(scope.digest()) || proposal!=null && (!actor.equals(scope.lead().executor())
                    || !proposal.template().equals(scope.template().id()))) throw expired();
            var permitted=scope.matches().stream().filter(x->proposal==null || assignments(x.targets()).equals(proposal.assignments())).toList();
            if (permitted.isEmpty()) throw expired();
            candidates.requireMandateRuntime(s,scope.template().id(),scope.allowed(),scope.alternates());
            // Narrow only complete, already authorized matches. Once quote publishes, any failure must roll back.
            var members=scope.allowed().stream().map(Target::member).toList();
            var offers=policy.billing().selectableOffers(s.billing(),scope.template().id(),members);
            if (offers==null) throw unavailable();
            var selectable=permitted.stream().filter(match->match.targets().stream().allMatch(t->offers.contains(t.member()))).toList();
            var terms=new Terms(s,m.payer(),scope.facts(),rules,"DELEGATED",map(body.get("replacementPolicy")),
                    scope.alternates(),m.id(),m.digest(),m.expiresAt());
            var frozen=plans.choose(terms,scope.template(),scope.example().sources(),selectable,decimal(body,"maxTotalWen"));
            plans.persist(s,frozen);
            String opId=id("op_");
            var result=signing.sign(s,root,m.payer(),frozen,opId,key,m,rules);
            return operations.record(s,m.payer(),"PROPOSE",key,opId,hash,new TeamOperations.Result(result));
        });
    }
}
