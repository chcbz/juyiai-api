package cn.jia.agent.service.impl.team.close;

import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.TeamExchange.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamAccess.*;
import cn.jia.agent.team.TeamState.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.team.TeamJson.*;
import static cn.jia.agent.service.impl.team.close.CloseProof.*;
import static cn.jia.agent.service.impl.team.close.CloseRows.check;

/** Inputs are edge projections, never a task directory, conversation transcript or a whole prior batch. */
final class CloseInputs {
    private final CloseRows rows;
    private final TeamAuthority authority;
    private final CloseDelivery deliveries;
    CloseInputs(CloseRows rows,TeamAuthority authority,CloseDelivery deliveries) {
        this.rows=rows; this.authority=authority; this.deliveries=deliveries;
    }
    record Draft(String node,String work,Executor actor,String execution,String receipt,String binding,String input,
                 String evidence,String ref,String port,String version,String mime,String hash,String content) {
        @Override public String toString() { return "Draft[private]"; }
    }
    void adopt(Current c,Seal seal) {
        var s=c.scope(); var r=c.run(); var node=c.frozen().plan().node(seal.nodeId()); var a=seal.outputs().getFirst();
        check(seal.outputs().size()==1 && "1".equals(a.version()));
        var fact=new Draft(node.nodeId(),seal.workItemId(),c.frozen().target(node.slot()).executor(),seal.executionId(),
                seal.receiptId(),seal.bindingDigest(),seal.inputDigest(),digest(seal.evidence()),a.refId(),a.port(),a.version(),
                a.mime(),sha(a.bytes()),text(a.bytes()));
        rows.put(s,r.generation(),"DRAFT",fact.work(),fact);
        rows.store.adopt(s,r.generation(),fact.node(),fact.work(),fact.version());
        long now=System.currentTimeMillis();
        var next=new Run(r.planId(),r.generation(),r.assignmentRevision(),r.grantId(),r.grantVersion(),r.controlVersion(),
                Math.incrementExact(r.eventVersion()),r.paused(),r.initialized(),r.replacementEnabled(),r.changes(),r.replacementVersion(),
                r.reserveTransactionId(),r.allocationRevision(),r.allocationDigest(),r.holdState(),r.blockedReason(),now);
        authority.advance(s,r,next,"ADOPTED",fact.node());
    }
    Optional<Question> question(Current c,TeamPlan.Node last) {
        var basis=notice(c.frozen().plan(),upstream(c,last));
        if (basis.fields().isEmpty()) return Optional.empty();
        long generation=c.run().generation();
        var q=question(basis,generation,last);
        // A prior or carried answer is verified against these sources before FINAL can consume it.
        if (rows.store.basis(c.scope(),generation,"DECISION",q.questionId())!=null
                || rows.store.basis(c.scope(),generation,"DECISION_SCOPE",last.nodeId())!=null) return Optional.empty();
        return Optional.of(q);
    }
    private static Question question(Notice basis,long generation,TeamPlan.Node last) {
        return new Question("q_"+generation+"_"+basis.digest(),basis.digest(),basis.fields(),List.of(last.nodeId()));
    }
    List<Asset> upstream(Current c,TeamPlan.Node node) {
        var result=new ArrayList<Asset>(); var plan=c.frozen().plan();
        for (var e:node.upstream()) {
            var ref=c.ref(e.nodeId()); var w=rows.item(c,e.nodeId(),"completed");
            long gen=ref.reusedFromGeneration()==0?c.run().generation():ref.reusedFromGeneration();
            var d=rows.get(c.scope(),gen,"DRAFT",ref.workItemId(),Draft.class);
            check(d!=null && ref.workItemId().equals(d.work()) && e.nodeId().equals(d.node()) && e.port().equals(d.port())
                    && ref.adoptedVersion().equals(d.version()) && c.frozen().target(plan.node(d.node()).slot()).executor().equals(d.actor())
                    && d.ref().equals(w.getResultArtifactId()) && d.hash().equals(sha(d.content().getBytes(UTF_8))));
            result.add(new Asset(d.ref(),"UPSTREAM",d.version(),d.mime(),d.content().getBytes(UTF_8),d.port(),""));
        }
        return result;
    }
    record Answer(String decisionId,String basisDigest,Map<String,String> choices) {}
    record DecisionScope(long generation,String basisDigest,Executor actor) {}
    private List<Choice> choices(Current c,TeamPlan.Node node,List<Asset> assets) {
        if (!"FINAL".equals(node.kind()) || !"notice:1".equals(c.frozen().plan().template())) return List.of();
        var basis=notice(c.frozen().plan(),assets);
        if (basis.fields().isEmpty()) return List.of();
        var s=c.scope(); long g=c.run().generation();
        var old=rows.get(s,g,"DECISION_SCOPE",node.nodeId(),DecisionScope.class);
        if (old!=null) {
            check(old.generation()<g && old.basisDigest().equals(basis.digest()) && old.actor().equals(c.frozen().target(node.slot()).executor()));
            g=old.generation();
        }
        var q=question(basis,g,node);
        check(canonical(q).equals(rows.store.basis(s,g,"QUESTION",q.questionId())));
        var answer=rows.get(s,g,"DECISION",q.questionId(),Answer.class);
        check(answer!=null && basis.digest().equals(answer.basisDigest()) && TeamPlan.id(answer.decisionId()));
        return basis.resolve(answer.choices());
    }
    record Scope(String plan,Executor actor,String instruction,List<CloseDelivery.Kept> retained) {}
    record Inputs(List<Asset> files,List<Choice> decisions) {}
    Inputs project(Current c,TeamPlan.Node node) {
        var assets=upstream(c,node); var decisions=choices(c,node,assets); long g=c.run().generation();
        if (!decisions.isEmpty()) assets.add(new Asset("dec_"+g,"DECISION","1","application/json",canonical(decisions).getBytes(UTF_8),"",""));
        var scope=rows.get(c.scope(),g,"REVISION_SCOPE",node.nodeId(),Scope.class);
        if (scope!=null) {
            validateScope(c,node,scope);
            for (var kept:scope.retained()) assets.add(deliveries.retained(c,kept));
            if (!scope.instruction().isEmpty()) assets.add(new Asset("edit_"+g+"_"+node.nodeId(),"INSTRUCTION","1","text/plain",
                    scope.instruction().getBytes(UTF_8),"",""));
        }
        return new Inputs(List.copyOf(assets),decisions);
    }
    private void validateScope(Current c,TeamPlan.Node node,Scope scope) {
        check(scope.actor().equals(c.frozen().target(node.slot()).executor()) && scope.plan().equals(c.run().planId())
                && (scope.retained().isEmpty() || "FINAL".equals(node.kind())));
        var ports=new HashSet<String>();
        for (var k:scope.retained()) check(node.outputs().contains(k.port()) && ports.add(k.port()));
    }
    // Closed, synthetic edit vocabulary. Reject ambiguous/free-form text rather than broadcasting it to a provider.
    static String directive(String raw,String node) {
        String value=raw.strip().replaceAll("[，,。！!、；;\\s]","");
        String label=switch (node) {
            case "shots" -> "分镜";
            case "social" -> "社群";
            case "questions" -> "答疑";
            case "merge" -> "统一措辞";
            default -> throw invalid();
        };
        if ("shots".equals(node) && "分镜：改为户外场景".equals(value)) return value;
        if ("shots".equals(node) && value.matches("(请)?(只|仅)?(修改|改|调整|把|将)?分镜(画面|稿|场景)?(改为|改成|换成|调整为|增加|突出|加入|用)?户外(画面|场景|镜头|风格)?(其余不变|其他不变|社群稿不变)?")) return "分镜：改为户外场景";
        if (value.matches("(请)?(只|仅)?(修改|改|调整|重做|优化)?"+label+"(稿|文案|表达|措辞)?(其余不变|其他不变|社群稿不变)?")) return "调整"+label;
        throw invalid();
    }
    void revise(Current c,Revision action,long next,List<String> ports,CloseDelivery.Batch batch) {
        var plan=c.frozen().plan(); var last=sink(plan); var template=TeamTemplates.resolve(plan.template(),last.outputs());
        var targets=action.targetNodeIds();
        require(!targets.isEmpty() && targets.stream().distinct().count()==targets.size() && next==c.run().generation()+1
                && targets.stream().flatMap(n->template.impact(n).stream()).distinct().sorted().toList().equals(ports));
        var edits=new TreeMap<String,String>();
        var parts=action.instruction().split("[；;\\n]",-1);
        require(parts.length==targets.size());
        for (String part:parts) {
            var matches=new TreeMap<String,String>();
            for (var id:targets) {
                try { matches.put(id,directive(part,id)); }
                catch (TeamFailure bad) { if (!"TEAM_INVALID".equals(bad.code())) throw bad; }
            }
            require(matches.size()==1 && edits.put(matches.firstKey(),matches.firstEntry().getValue())==null);
        }
        var kept=deliveries.freeze(c,batch,ports);
        for (var e:edits.entrySet()) {
            var node=plan.node(e.getKey());
            var scope=new Scope(c.run().planId(),c.frozen().target(node.slot()).executor(),e.getValue(),node.equals(last)?kept:List.of());
            rows.put(c.scope(),next,"REVISION_SCOPE",node.nodeId(),scope);
        }
        if (!edits.containsKey(last.nodeId())) rows.put(c.scope(),next,"REVISION_SCOPE",last.nodeId(),
                new Scope(c.run().planId(),c.frozen().target(last.slot()).executor(),"",kept));
        carryDecision(c,next,targets);
    }
    void carry(Current c,long next,List<String> changed) {
        check(next==c.run().generation()+1);
        for (String id:changed) {
            var scope=rows.get(c.scope(),c.run().generation(),"REVISION_SCOPE",id,Scope.class);
            if (scope==null) continue;
            var node=c.frozen().plan().node(id); validateScope(c,node,scope);
            for (var k:scope.retained()) deliveries.retained(c,k);
            rows.put(c.scope(),next,"REVISION_SCOPE",id,scope);
        }
        carryDecision(c,next,changed);
    }
    private void carryDecision(Current c,long next,List<String> changed) {
        var plan=c.frozen().plan(); var last=sink(plan);
        if (!"notice:1".equals(plan.template()) || last.upstream().stream().anyMatch(e->changed.contains(e.nodeId()))) return;
        var inputs=upstream(c,last);
        if (choices(c,last,inputs).isEmpty()) return;
        var prior=rows.get(c.scope(),c.run().generation(),"DECISION_SCOPE",last.nodeId(),DecisionScope.class);
        var ref=prior!=null?prior:new DecisionScope(c.run().generation(),notice(plan,inputs).digest(),c.frozen().target(last.slot()).executor());
        rows.put(c.scope(),next,"DECISION_SCOPE",last.nodeId(),ref);
    }
}
