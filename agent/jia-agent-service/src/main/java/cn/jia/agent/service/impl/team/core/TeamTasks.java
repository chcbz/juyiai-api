package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.AgentTaskWorkItemDao;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;
import static cn.jia.agent.service.impl.team.core.TeamOperations.*;

/** Owner use cases. Payer always comes from the authenticated subject, not from S or the executor. */
@Service
public class TeamTasks {
    private final TeamAuthority authority;
    private final TeamStore store;
    private final TeamPolicy policy;
    private final TeamMaterials materials;
    private final TeamOperations operations;
    private final TeamPreviews previews;
    private final TeamMandates mandates;
    private final AgentTaskWorkItemDao work;
    public TeamTasks(TeamAuthority authority,TeamStore store,TeamPolicy policy,TeamMaterials materials,
                     TeamOperations operations,TeamPreviews previews,TeamMandates mandates,AgentTaskWorkItemDao work) {
        this.authority=authority; this.store=store; this.policy=policy; this.materials=materials;
        this.operations=operations; this.previews=previews; this.mandates=mandates; this.work=work;
    }
    public Map<String,Object> post(TeamScope s,String payer,String op,String key,String mandateId,Map<String,Object> raw) {
        var m=parse(op,raw);
        if (op.equals("REVOKE")) require(TeamPlan.id(mandateId));
        Map<String,Object> payload=op.equals("REVOKE")?Map.of("mandateId",mandateId,"request",m):m;
        return operations.post(s,payer,op,key,payload,(root,id)->switch (op) {
            case "PREVIEW" -> previews.preview(s,payer,root,m);
            case "CONFIRM" -> previews.confirm(s,payer,root,m,key,id);
            case "MANDATE_PREVIEW" -> mandates.preview(s,payer,root,m);
            case "MANDATE" -> mandates.authorize(s,payer,root,m);
            case "REVOKE" -> new Result(mandates.get(s,payer,root,mandateId,decimal(m,"mandateVersion")));
            case "CONTROL", "ANSWER" -> control(s,payer,root,m,op,id);
            default -> throw invalid();
        });
    }
    public Map<String,Object> mandate(TeamScope s,String payer,String mandateId) {
        require(TeamPlan.id(mandateId));
        return authority.root(s,root->response(s,mandates.get(s,payer,root,mandateId,null)));
    }
    public Map<String,Object> options(TeamScope s,String payer) {
        return authority.root(s,root->{
            var out=response(s,Map.of("taskVersion",root.getTaskVersion().toString()));
            if (authority.marked(s)) {
                var c=authority.current(s,root); owner(c,payer);
                out.put("activePlan",true); out.put("templates",List.of()); out.put("files",List.of());
                out.put("maxMembers",c.frozen().plan().participants().size()); out.put("feeRevision",c.frozen().quote().feeRevision());
                out.put("requirementRevision",Long.toString(c.frozen().requirementRevision()));
                return out;
            }
            TeamSigning.open(root);
            var rules=policy.newOrder(s); var facts=materials.facts(s,root);
            out.put("activePlan",false); out.put("maxMembers",rules.maxMembers()); out.put("feeRevision",rules.feeRevision());
            out.put("requirementRevision",Long.toString(facts.revision())); out.put("files",materials.files(s,facts));
            out.put("templates",TeamTemplates.ALL.stream().filter(t->rules.templates().contains(t.id()) && t.slots().size()<=rules.maxMembers())
                    .map(t->Map.of("template",t.id(),"goals",t.goals(),"slots",t.slots(),"sourceSlots",t.sourceSlots())).toList());
            var active=store.mandate(s,null);
            if (active!=null && active.payer().equals(payer) && "ACTIVE".equals(TeamMandates.status(active,root))) out.put("activeMandateId",active.id());
            return out;
        });
    }
    private static void owner(Current c,String payer) { if (!c.frozen().payerUserId().equals(payer)) throw missing(); }
    public Map<String,Object> snapshot(TeamScope s,String payer) {
        return authority.locked(s,(root,c)->{
            owner(c,payer); var run=c.run(); var f=c.frozen();
            var out=response(s,TeamPlans.display(s,f));
            out.put("taskVersion",root.getTaskVersion().toString()); out.put("status",root.getRewardStatus()); out.put("mode",f.mode());
            out.put("generation",Long.toString(run.generation())); out.put("controlVersion",Long.toString(run.controlVersion()));
            out.put("eventVersion",Long.toString(run.eventVersion())); out.put("assignmentRevision",Long.toString(run.assignmentRevision()));
            out.put("allocationRevision",Long.toString(run.allocationRevision())); out.put("paused",run.paused()); out.put("holdState",run.holdState());
            if (!run.replacementEnabled()) {
                var disabled=new LinkedHashMap<>(f.replacementPolicy());
                disabled.put("enabled",false); disabled.put("alternates",List.of()); disabled.put("maxChanges",0);
                out.put("replacementPolicy",disabled);
            }
            if (!run.blockedReason().isEmpty()) out.put("blockedReason",run.blockedReason());
            var list=new ArrayList<Map<String,Object>>();
            for (var ref:c.refs()) {
                var item=work.findByTaskAndWorkItemId(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),ref.workItemId());
                if (item==null || !TeamState.WORK_TYPE.equals(item.getWorkType())) throw unavailable();
                Map<String,Object> view=new LinkedHashMap<>(Map.of("nodeId",ref.nodeId(),"workItemId",ref.workItemId(),"status",item.getStatus()));
                if (!ref.adoptedVersion().isEmpty()) view.put("adoptedVersion",ref.adoptedVersion());
                if (ref.reusedFromGeneration()>0) view.put("reusedFromGeneration",Long.toString(ref.reusedFromGeneration()));
                list.add(view);
            }
            out.put("nodes",list);
            var actions=new ArrayList<String>();
            var question=authority.pending(s,run.generation());
            var delivery=authority.delivery(s,run.generation());
            delivery.ifPresent(d->out.put("deliveryRef",d));
            if (run.holdState().equals("HELD")) {
                actions.add("CANCEL");
                if (delivery.isPresent() && "reviewing".equals(root.getRewardStatus())) {
                    if (!"GRANT_REVOKED".equals(run.blockedReason())) actions.add("REVISE");
                    actions.add("ACCEPT");
                } else if (!"GRANT_REVOKED".equals(run.blockedReason())) {
                    if (run.replacementEnabled()) actions.add("DISABLE_REPLACEMENT");
                    actions.add(run.paused()?"RESUME":"PAUSE_NEW");
                    question.ifPresent(q->{out.put("question",q); actions.add("ANSWER");});
                    if ("blocked".equals(root.getRewardStatus()) && !run.paused() && question.isEmpty()) {
                        // Only a drained failure with room for its successor graph can enter replacement.
                        if (run.initialized() && "FAILED".equals(run.blockedReason()) && delivery.isEmpty()
                                && policy.mayPreviewReplacement(run.changes())) actions.add("PREVIEW_REPLACEMENT");
                        try { if (policy.provider(TeamPorts.Dispatch.class).recoverable(c)) actions.add("RECOVER_FAILED"); }
                        catch (TeamFailure absent) { if (absent.status()!=503) throw absent; }
                    }
                }
            }
            out.put("allowedActions",actions);
            return out;
        });
    }
    private Result control(TeamScope s,String payer,AgentTaskMetaEntity root,Map<String,Object> m,String op,String id) {
        var c=authority.current(s,root); owner(c,payer);
        var r=c.run(); boolean answer=op.equals("ANSWER");
        if (!r.planId().equals(m.get("planId")) || r.generation()!=decimal(m,"generation") || r.controlVersion()!=decimal(m,"controlVersion")
                || !r.holdState().equals("HELD") || !Set.of("assigned","running","blocked").contains(root.getRewardStatus()))
            throw new TeamFailure(answer?"DECISION_STALE":"PLAN_STALE");
        long now=System.currentTimeMillis();
        String action=answer?"ANSWER":text(m,"action");
        if (!Set.of("PAUSE_NEW","DISABLE_REPLACEMENT").contains(action)) authority.active(c);
        String decision="";
        Run next;
        switch (action) {
            case "RECOVER_FAILED" -> {
                var dispatch=policy.provider(TeamPorts.Dispatch.class);
                if (!"blocked".equals(root.getRewardStatus()) || r.paused() || !dispatch.recoverable(c) || authority.pending(s,r.generation()).isPresent()) throw stale();
                var failed=c.refs().stream().filter(ref->"failed".equals(work.findByTaskAndWorkItemId(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),ref.workItemId()).getStatus()))
                        .map(NodeRef::nodeId).sorted().toList();
                if (!failed.equals(names(m,"targetNodeIds"))) throw stale();
                dispatch.recover(c,failed);
                next=authority.rebased(c,failed);
            }
            case "ANSWER" -> {
                var q=authority.pending(s,r.generation()).orElseThrow(()->new TeamFailure("DECISION_STALE"));
                if (!q.questionId().equals(m.get("questionId")) || !q.basisDigest().equals(m.get("basisDigest"))) throw new TeamFailure("DECISION_STALE");
                var choices=new TreeMap<String,String>();
                for (var choice:items(m,"choices")) choices.put(text(choice,"fieldId"),text(choice,"optionId"));
                require(choices.size()==q.fields().size() && q.fields().stream().allMatch(f->f.options().stream().anyMatch(o->o.optionId().equals(choices.get(f.fieldId())))));
                decision=policy.provider(TeamPorts.Chat.class).answer(c,q.questionId(),q.basisDigest(),Map.copyOf(choices));
                if (!TeamPlan.id(decision)) throw unavailable();
                var basis=Map.of("decisionId",decision,"basisDigest",q.basisDigest(),"choices",choices);
                store.basis(s,r.generation(),"DECISION",q.questionId(),TeamJson.digest(basis),TeamJson.canonical(basis),now);
                next=r.controls(r.paused(),r.initialized(),r.replacementEnabled(),"QUESTION".equals(r.blockedReason())?"":r.blockedReason(),now);
                authority.advance(s,r,next,"ANSWERED",decision);
            }
            default -> {
                boolean disable=action.equals("DISABLE_REPLACEMENT");
                boolean pause=disable?r.paused():action.equals("PAUSE_NEW");
                if (disable?!r.replacementEnabled():pause==r.paused()) throw stale();
                next=r.controls(pause,r.initialized(),!disable && r.replacementEnabled(),r.blockedReason(),now);
                authority.advance(s,r,next,"CONTROL",id);
            }
        }
        Map<String,Object> out=new LinkedHashMap<>(Map.of("generation",Long.toString(next.generation()),"controlVersion",Long.toString(next.controlVersion())));
        if (answer) out.put("decisionId",decision);
        return new Result(out);
    }
}
