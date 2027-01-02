package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.funding.FundedBountyLegacyGuard;
import cn.jia.agent.service.impl.AgentLegacyTaskCompatibilityService;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamPlans.*;
import static cn.jia.agent.service.impl.team.core.TeamCandidates.*;

/** The only T1 path for CONFIRM and delegated ProposeTeam. Caller holds S and has already checked replay. */
@Service
public class TeamSigning {
    private final TeamStore store;
    private final TeamPolicy policy;
    private final TeamMaterials materials;
    private final TeamCandidates candidates;
    private final AgentTaskExecutionGrantDao grants;
    private final AgentTaskMemberDao members;
    private final AgentTaskWorkItemDao work;
    private final AgentLegacyTaskCompatibilityService legacy;
    private final FundedBountyLegacyGuard funding;
    public TeamSigning(TeamStore store,TeamPolicy policy,TeamMaterials materials,TeamCandidates candidates,
            AgentTaskExecutionGrantDao grants,AgentTaskMemberDao members,AgentTaskWorkItemDao work,
            AgentLegacyTaskCompatibilityService legacy,FundedBountyLegacyGuard funding) {
        this.store=store; this.policy=policy; this.materials=materials; this.candidates=candidates;
        this.grants=grants; this.members=members; this.work=work; this.legacy=legacy; this.funding=funding;
    }
    public static void open(AgentTaskMetaEntity root) {
        // The published text templates have no independent review or privileged-tool stage.
        if (!"low".equals(root.getRiskLevel()) || !Boolean.FALSE.equals(root.getReviewRequired())) throw new TeamFailure("NOT_ELIGIBLE");
        if (!"open".equals(root.getRewardStatus()) || !"single".equals(root.getCollaborationMode()) || root.getAssignedAgentId()!=null
                || root.getTaskVersion()==null || root.getTaskVersion()==Long.MAX_VALUE) throw stale();
    }
    Map<String,Object> sign(TeamScope s,AgentTaskMetaEntity root,String payer,Frozen f,String opId,String key,
                            TeamStore.Mandate mandate,TeamPolicy.Rules rules) {
        open(root);
        var team=f.plan(); long now=System.currentTimeMillis();
        boolean delegated=mandate!=null;
        if (delegated!=f.mode().equals("DELEGATED") || !payer.equals(f.payerUserId()) || !f.policyRevision().equals(rules.revision())
                || !rules.templates().contains(team.template()) || team.participants().size()>rules.maxMembers()
                || team.parallelism()>rules.maxParallel() || !rules.feeRevision().equals(f.quote().feeRevision())
                || f.quote().expiresAtMs()<=now || f.taskVersion()!=root.getTaskVersion() || store.hasRun(s)) throw stale();
        var active=store.mandate(s,null);
        if (delegated && (!mandate.equals(active) || !mandate.payer().equals(payer) || !mandate.id().equals(f.mandateId()) || mandate.expiresAt()<=now))
            throw new TeamFailure("MANDATE_STALE");
        if (grants.findActiveByTask(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId())!=null || store.marked(s)) throw stale();
        funding.requireAssignmentAllowed(s.tenantId(),s.clientId(),s.taskId(),delegated,team.participants().size(),true);
        var template=TeamTemplates.resolve(team.template(),team.nodes().stream().filter(n->n.kind().equals("FINAL")).findFirst().orElseThrow().outputs());
        try { replacement(template,f.replacementPolicy(),rules,delegated,now); }
        catch (TeamFailure expired) { throw stale(); }
        for (var target:f.targets()) if (!TeamJson.canonical(target).equals(store.target(s,f.planId(),target))) throw stale();
        var selected=picks(f.targets()); var alternate=picks(f.alternates());
        var union=new ArrayList<>(selected); union.addAll(alternate);
        var pool=candidates.lockBindings(s,template,union);
        var current=pool.targets(selected); distinct(current);
        var substitutes=pool.targets(alternate);
        var facts=materials.facts(s,root);
        if (team.sources().stream().anyMatch(source->facts.inputs().stream().noneMatch(i->source.fileId().equals(i.fileId())
                && source.version().equals(Integer.toString(i.version())) && source.byteLength()==i.byteLength() && source.sha256().equals(i.contentHash())))) throw stale();
        if (!team.equals(template.compile(assignments(current),team.sources(),rules.maxParallel()))
                || !facts.requirement().equals(f.requirementDigest()) || facts.revision()!=f.requirementRevision()
                || !facts.catalogue().equals(f.catalogueDigest()) || !bindingDigest(team,current).equals(f.bindingSetDigest())
                || !authority(payer,facts.catalogue(),team,f.replacementPolicy(),substitutes,delegated?mandate.digest():"").equals(f.authorityDigest())) throw stale();
        if (!members.listByTask(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId()).isEmpty()
                || !work.listByTaskForUpdate(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),500).isEmpty()) throw stale();
        var recheck=candidates.requireRuntime(s,template.id(),current,substitutes);
        materials.freeze(s,facts);
        long revision=Math.incrementExact(f.taskVersion());
        store.assign(s,f.taskVersion(),team.lead().agentId(),team.participants().size(),now);
        root.setAssignedAgentId(team.lead().agentId()).setCoordinatorAgentId(team.lead().agentId()).setMaxAgents(team.participants().size())
                .setAssignedAt(now).setRewardStatus("assigned").setCollaborationMode("team").setTaskVersion(revision);
        legacy.acceptedTeamMembers(root,team,delegated,now);
        String grant=grant(s,f,revision,opId,key,now);
        createWork(s,team,1);
        if (active!=null) store.finish(s,active,delegated?"CONSUMED":active.expiresAt()<=now?"EXPIRED":"SUPERSEDED",
                delegated?f.planId():"",delegated?opId:"");
        verifyQuote(f.quote(),f.planDigest(),current.stream().map(Target::member).toList(),rules.feeRevision(),Long.MAX_VALUE,System.currentTimeMillis());
        if (delegated && mandate.expiresAt()<=System.currentTimeMillis()) throw new TeamFailure("MANDATE_STALE");
        var held=policy.billing().hold(s.billing(),payer,f.quote().quoteId(),f.planDigest());
        if (held==null || held.state()!=TeamBilling.State.HELD || held.totalWen()!=f.quote().totalWen() || held.allocationRevision()!=1
                || !TeamPlan.id(held.reserveTransactionId()) || !f.quote().allocationDigest().equals(held.allocationDigest())) throw new TeamFailure("HOLD_UNAVAILABLE");
        if (delegated && mandate.expiresAt()<=System.currentTimeMillis()) throw new TeamFailure("MANDATE_STALE");
        var run=new Run(f.planId(),1,revision,grant,1,1,1,false,false,Boolean.TRUE.equals(f.replacementPolicy().get("enabled")),0,1,
                held.reserveTransactionId(),held.allocationRevision(),held.allocationDigest(),"HELD","INITIALIZING",now);
        store.start(s,run);
        store.intent(s,run,"INIT",team.lead().agentId(),now);
        store.intent(s,run,"CONFIRMED",opId,now);
        // A wallet lock can outlive the registration. Reject before recording success; T1 rolls back as a unit.
        recheck.run();
        return Map.of("planId",f.planId(),"generation","1","taskVersion",Long.toString(revision),"controlVersion","1","holdState","HELD");
    }
    /** Parent deliberately carries no ordinary operation and no global input manifest. */
    public String grant(TeamScope s,Frozen f,long revision,String opId,String key,long now) {
        var lead=f.target(f.plan().lead().slot());
        var g=new AgentTaskExecutionGrantEntity();
        g.setTenantId(s.tenantId()); g.setClientId(s.clientId());
        g.setOwnerJiacn(s.ownerJiacn()).setTaskId(s.taskId()).setGrantId(id(TeamState.GRANT_PREFIX))
                .setRequirementRevision(f.requirementRevision()).setAssignmentRevision(revision).setTargetAgentId(lead.executor().agentId())
                .setExecutorOwnerJiacn(lead.executor().ownerJiacn()).setExecutorBindingId(lead.executor().bindingId())
                .setExternalPolicyRevision(lead.policyRevision()).setPermittedOperationsJson("[]").setInputScopeJson("[]")
                .setPermittedToolPolicyRef(TeamState.PURPOSE).setPolicyRevision(TeamState.PURPOSE).setAllowOwnTaskDerivedAssets(false)
                .setSourceBusinessActionId("TEAM:"+opId).setIdempotencyKey(key).setRequestHash(f.planDigest())
                .setGrantVersion(1L).setState("ACTIVE").setIssuedBy(s.ownerJiacn()).setCreatedAt(now);
        grants.insert(g);
        return g.getGrantId();
    }
    private void createWork(TeamScope s,TeamPlan plan,long generation) {
        var ids=new TreeMap<String,String>();
        for (var n:plan.nodes()) ids.put(n.nodeId(),id("tw_"));
        var actors=plan.participants().stream().collect(java.util.stream.Collectors.toMap(TeamPlan.Participant::slot,TeamPlan.Participant::agentId));
        for (var n:plan.nodes()) {
            var item=new AgentTaskWorkItemDTO();
            item.setTaskId(s.taskId()); item.setWorkItemId(ids.get(n.nodeId())); item.setTitle(n.nodeId());
            item.setWorkType(TeamState.WORK_TYPE); item.setAssigneeAgentId(actors.get(n.slot())); item.setRequiredItem(true);
            item.setStatus("pending"); item.setPriority(0); item.setAttemptCount(0); item.setMaxAttempts(3);
            item.setDependencyJson(TeamJson.canonical(n.upstream().stream().map(e->ids.get(e.nodeId())).distinct().sorted().toList()));
            if (work.insert(s.tenantId(),s.clientId(),s.ownerJiacn(),item)!=1) throw stale();
            store.ref(s,generation,new NodeRef(n.nodeId(),item.getWorkItemId(),"",0));
        }
    }
}
