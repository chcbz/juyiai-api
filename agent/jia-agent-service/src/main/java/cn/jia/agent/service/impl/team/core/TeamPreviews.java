package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;
import static cn.jia.agent.service.impl.team.core.TeamCandidates.*;
import static cn.jia.agent.service.impl.team.core.TeamPlans.*;

@Service
public class TeamPreviews {
    private final TeamPolicy policy;
    private final TeamCandidates candidates;
    private final TeamMaterials materials;
    private final TeamPlans plans;
    private final TeamSigning signing;
    public TeamPreviews(TeamPolicy policy,TeamCandidates candidates,TeamMaterials materials,TeamPlans plans,TeamSigning signing) {
        this.policy=policy; this.candidates=candidates; this.materials=materials; this.plans=plans; this.signing=signing;
    }
    public TeamOperations.Result preview(TeamScope s,String payer,AgentTaskMetaEntity root,Map<String,Object> m) {
        TeamSigning.open(root);
        var rules=policy.newOrder(s);
        var template=TeamTemplates.resolve((String)m.get("template"),names(m,"goals"));
        String mode=text(m,"mode"); boolean manual=mode.equals("MANUAL");
        var preferences=picks(m,"preferences"); var replacement=map(m.get("replacementPolicy"));
        require(!manual || preferences.size()==template.slots().size());
        replacement(template,replacement,rules,false,System.currentTimeMillis());
        var facts=materials.facts(s,root); var sources=facts.select(m);
        if (!rules.templates().contains(template.id()) || template.slots().size()>rules.maxMembers()) return unavailable(replacement,"TEAM_LIMIT");
        if (!manual && !rules.recommendation()) return unavailable(replacement,"TEAM_UNAVAILABLE");
        var required=new ArrayList<>(preferences); var alt=picks(replacement,"alternates"); required.addAll(alt);
        Pool pool;
        List<Match> matches;
        try {
            pool=candidates.pool(s,template,required,manual?0:rules.searchBudget(),false);
            if (manual) matches=search(pool,template.slots(),preferences,alt,8);
            else {
                pool=pool.recommended(template.slots(),preferences,alt);
                matches=bestRecommendations(pool,template.slots(),preferences,alt,rules.searchBudget());
            }
        } catch (TeamFailure failure) {
            if (!Set.of("NOT_ELIGIBLE","TEAM_LIMIT").contains(failure.code())) throw failure;
            return unavailable(replacement,failure.code());
        }
        var alternates=pool.targets(alt);
        var valid=matches.stream().filter(match->!conflicts(match.targets(),alternates)).toList();
        if (valid.isEmpty()) return unavailable(replacement,pool.truncated()?"TEAM_LIMIT":"NOT_ELIGIBLE");
        Frozen best;
        try {
            best=choose(valid,Long.MAX_VALUE,match->{
                var plan=template.compile(assignments(match.targets()),sources,rules.maxParallel());
                return plans.quote(s,payer,facts,rules,plan,mode,match.targets(),replacement,alternates,"","",Long.MAX_VALUE);
            });
        } catch (TeamFailure exhausted) {
            if (!"TEAM_LIMIT".equals(exhausted.code())) throw exhausted;
            return unavailable(replacement,exhausted.code());
        }
        plans.persist(s,best);
        var data=display(s,best);
        data.put("available",true); data.put("reasons",List.of()); data.put("candidates",pool.candidates(s));
        data.put("taskVersion",Long.toString(best.taskVersion())); data.put("requirementRevision",Long.toString(best.requirementRevision()));
        data.put("quoteId",best.quote().quoteId()); data.put("expiresAtMs",Long.toString(best.quote().expiresAtMs()));
        data.put("assignments",roster(best.plan()));
        return new TeamOperations.Result(data,TeamOperations.guard(best.plan(),pool.rows().values().stream().map(Ranked::target).toList(),facts.catalogue()));
    }
    static boolean conflicts(List<Target> selected,List<Target> alternates) {
        return alternates.stream().anyMatch(a->selected.stream().anyMatch(t->t.executor().agentId().equals(a.executor().agentId())
                || t.executor().bindingId()==a.executor().bindingId()));
    }
    private static TeamOperations.Result unavailable(Map<String,Object> replacement,String reason) {
        return new TeamOperations.Result(Map.of("available",false,"reasons",List.of(reason),"candidates",List.of(),"replacementPolicy",replacement));
    }
    public TeamOperations.Result confirm(TeamScope s,String payer,AgentTaskMetaEntity root,Map<String,Object> m,String key,String operationId) {
        var rules=policy.newOrder(s);
        var f=plans.load(s,text(m,"planId"));
        if (!Set.of("MANUAL","RECOMMENDED").contains(f.mode()) || !f.mandateId().isEmpty() || !f.payerUserId().equals(payer)
                || f.taskVersion()!=decimal(m,"taskVersion") || f.requirementRevision()!=decimal(m,"requirementRevision")
                || !f.planDigest().equals(m.get("planDigest")) || !f.quote().quoteId().equals(m.get("quoteId"))
                || !roster(f.plan()).equals(m.get("assignments"))) throw stale();
        return new TeamOperations.Result(signing.sign(s,root,payer,f,operationId,key,null,rules));
    }
}
