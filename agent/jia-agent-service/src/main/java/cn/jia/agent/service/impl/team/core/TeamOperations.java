package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.Target;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.function.BiFunction;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.team.TeamJson.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;

/** Shared owner receipt contract including SWAP. Lookup is in the original S transaction, before admission. */
@Service
public class TeamOperations {
    public record Result(Map<String,Object> data,Map<String,Object> guard) {
        public Result(Map<String,Object> data) { this(data,Map.of()); }
    }
    private final TeamAuthority authority;
    private final TeamStore store;
    private final TeamMaterials materials;
    private final TeamCandidates candidates;
    public TeamOperations(TeamAuthority authority,TeamStore store,TeamMaterials materials,TeamCandidates candidates) {
        this.authority=authority; this.store=store; this.materials=materials; this.candidates=candidates;
    }
    public static Map<String,Object> guard(TeamPlan plan,List<Target> displayed,String catalogue) {
        var targets=displayed.stream().distinct().sorted(Comparator.comparing(Target::slot)
                .thenComparing(t->t.executor().agentId(),UTF8)).toList();
        return Map.of("template",plan.template(),"goals",plan.nodes().stream().filter(n->"FINAL".equals(n.kind())).findFirst().orElseThrow().outputs(),
                "catalogue",catalogue,"sources",plan.sources(),"bindings",TeamPlans.bindings(targets));
    }
    /** The team being changed, not the proposed successor or incidental progress events. */
    public static Map<String,String> swapVersion(TeamState.Run run) {
        return Map.of("planId",run.planId(),"generation",Long.toString(run.generation()),
                "controlVersion",Long.toString(run.controlVersion()),"assignmentRevision",Long.toString(run.assignmentRevision()));
    }
    public static Map<String,Object> response(TeamScope s,Map<String,Object> data) {
        var out=new LinkedHashMap<>(data);
        out.put("schema","team-2"); out.put("taskId",s.taskId()); out.put("serverTimeMs",Long.toString(System.currentTimeMillis()));
        return out;
    }
    public static void check(String actor,String operation,String key) {
        require(TeamPlan.id(actor) && operation!=null && OPERATIONS.contains(operation) && key!=null && key.matches("[!-~]{16,100}"));
    }
    public Map<String,Object> post(TeamScope s,String payer,String op,String key,Map<String,Object> payload,
                                    BiFunction<AgentTaskMetaEntity,String,Result> action) {
        check(payer,op,key);
        String hash=digest(payload);
        return authority.root(s,root->{
            var old=store.operation(s,payer,op,key);
            if (old!=null) {
                if (!old.hash().equals(hash)) throw new TeamFailure("KEY_REUSED");
                return replay(s,root,payer,op,old);
            }
            String id=TeamPlans.id("op_");
            Result result=action.apply(root,id);
            if (result==null || result.data().isEmpty() || op.equals("SWAP_PREVIEW") && result.guard().isEmpty()) throw unavailable();
            return record(s,payer,op,key,id,hash,result);
        });
    }
    Map<String,Object> record(TeamScope s,String actor,String op,String key,String id,String hash,Result result) {
        var data=response(s,result.data());
        // A late revocation of a consumed mandate points to the original T1, not to the lookup action.
        data.putIfAbsent("operationId",id); data.put("state","COMMITTED");
        String json=canonical(data);
        store.receipt(s,actor,op,key,new TeamStore.Operation(id,hash,json,canonical(result.guard())),System.currentTimeMillis());
        return object(json);
    }
    public Map<String,Object> lookup(TeamScope s,String payer,String op,String key) {
        check(payer,op,key);
        return authority.root(s,root->{
            var receipt=store.operation(s,payer,op,key);
            if (receipt==null) throw missing();
            return replay(s,root,payer,op,receipt);
        });
    }
    private Map<String,Object> replay(TeamScope s,AgentTaskMetaEntity root,String payer,String op,TeamStore.Operation receipt) {
        var guard=object(receipt.guard());
        var data=object(receipt.response());
        boolean pricedPreview="PREVIEW".equals(op) && Boolean.TRUE.equals(data.get("available"));
        boolean mandatePreview="MANDATE_PREVIEW".equals(op);
        boolean swapPreview="SWAP_PREVIEW".equals(op);
        if ((mandatePreview || swapPreview) && guard.isEmpty()) throw stale();
        if (!guard.isEmpty()) {
            try {
                if ((mandatePreview || swapPreview) && decimal(data,"expiresAtMs")<=System.currentTimeMillis()) throw stale();
                if (swapPreview) {
                    var run=store.run(s);
                    if (run==null || !"HELD".equals(run.holdState()) || !swapVersion(run).equals(guard.get("run"))) throw stale();
                }
                var facts=materials.facts(s,root);
                // A text edit can keep the same files and roster. Older mandate guards lack version proof.
                var versions=mandatePreview?guard:data;
                if ((pricedPreview || mandatePreview) && (!Long.toString(facts.version()).equals(versions.get("taskVersion"))
                        || !Long.toString(facts.revision()).equals(versions.get("requirementRevision")))) throw stale();
                if (!facts.catalogue().equals(guard.get("catalogue"))) throw stale();
                for (var source:items(guard,"sources")) if (facts.inputs().stream().noneMatch(i->i.fileId().equals(source.get("fileId"))
                        && i.contentHash().equals(source.get("sha256")) && Integer.toString(i.version()).equals(source.get("version"))
                        && Integer.valueOf((int)i.byteLength()).equals(source.get("byteLength")))) throw stale();
                var template=TeamTemplates.resolve(text(guard,"template"),names(guard,"goals"));
                var picks=TeamCandidates.picks(guard,"bindings");
                var targets=candidates.pool(s,template,picks,0,false).targets(picks);
                if (!digest(TeamPlans.bindings(targets)).equals(digest(guard.get("bindings")))) throw stale();
            } catch (TeamFailure lost) { throw stale(); }
        }
        if (pricedPreview) {
            if (guard.isEmpty() || !candidates.previewAvailable(s,payer,text(data,"quoteId"),text(data,"planDigest"))) throw stale();
        }
        return data;
    }
}
