package cn.jia.agent.service.impl.team.replacement;

import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling.Quote;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;

/** A slot, not a single node or a provider account, is the indivisible unit of compensation. */
final class SwapRules {
    private SwapRules() {}
    static TeamFailure blocked() { return new TeamFailure("REPLACEMENT_BLOCKED"); }
    static void check(boolean ok) { if (!ok) throw blocked(); }
    static List<String> slots(TeamPlan plan,List<String> failed) {
        check(!failed.isEmpty() && new HashSet<>(failed).size()==failed.size()
                && plan.nodes().stream().map(TeamPlan.Node::nodeId).toList().containsAll(failed));
        return failed.stream().map(id->plan.node(id).slot()).distinct().sorted().toList();
    }
    static String disposition(Quote old,Quote next,boolean contribution) {
        if (contribution) return "MANUAL_REVIEW";
        boolean same=old.feeRevision().equals(next.feeRevision()) && old.feeBps()==next.feeBps()
                && old.totalWen()==next.totalWen() && old.totalFeeWen()==next.totalFeeWen()
                && old.lines().size()==next.lines().size();
        for (int i=0;same && i<old.lines().size();i++) {
            var a=old.lines().get(i); var b=next.lines().get(i);
            same=a.member().slot().equals(b.member().slot()) && a.grossWen()==b.grossWen()
                    && a.feeWen()==b.feeWen() && a.netWen()==b.netWen();
        }
        return same?"CONFIRMABLE":"NEW_ORDER_REQUIRED";
    }
    static boolean authorized(Current c,Target t,long now) {
        var f=c.frozen(); var p=f.replacementPolicy();
        return c.run().replacementEnabled() && Boolean.TRUE.equals(p.get("enabled"))
                && c.run().changes()<(int)p.get("maxChanges") && now<decimal(p,"expiresAtMs")
                && !names(p,"lockedSlots").contains(t.slot())
                && !("DELEGATED".equals(f.mode()) && f.plan().lead().slot().equals(t.slot()))
                && f.alternates().stream().anyMatch(a->sameBinding(a,t));
    }
    static boolean sameBinding(Target a,Target b) {
        return TeamPlans.bindings(List.of(a)).equals(TeamPlans.bindings(List.of(b)));
    }
    record Access(String slot,String agentId,String refId,String version,String action) {}
    static List<Access> access(Current c,List<Target> replacements,long now) {
        var result=new LinkedHashSet<Access>(); var plan=c.frozen().plan();
        for (var t:replacements) {
            if (authorized(c,t,now)) continue;
            for (var n:plan.nodes()) if (n.slot().equals(t.slot())) {
                for (var src:plan.sources()) if (n.sources().contains(src.slot()))
                    result.add(new Access(t.slot(),t.executor().agentId(),src.slot(),src.version(),"READ"));
                for (var e:n.upstream()) {
                    var ref=c.ref(e.nodeId());
                    // Existing artifacts use the exact adoption version; future handoffs are plan edges, not file handles.
                    result.add(new Access(t.slot(),t.executor().agentId(),e.nodeId()+":"+e.port(),
                            ref.adoptedVersion().isEmpty()?Long.toString(Math.incrementExact(c.run().generation())):ref.adoptedVersion(),"RECEIVE"));
                }
            }
        }
        return result.stream().sorted(Comparator.comparing(Access::slot).thenComparing(Access::agentId,UTF8)
                .thenComparing(Access::refId,UTF8).thenComparing(Access::action)).toList();
    }
    record Policy(Map<String,Object> rules,List<Target> remaining) {}
    static Policy successor(Current c,List<Target> team,boolean expanded,int limit,long now) {
        var f=c.frozen(); var p=new TreeMap<>(f.replacementPolicy());
        boolean leadChanged=!team.contains(f.target(f.plan().lead().slot()));
        var remaining=f.alternates().stream().filter(a->team.stream().noneMatch(t->
                t.executor().agentId().equals(a.executor().agentId()) || t.executor().bindingId()==a.executor().bindingId()))
                .filter(a->!leadChanged && !expanded && authorized(c,a,now)).toList();
        int max=Math.min(limit,(int)p.get("maxChanges"));
        if (c.run().changes()+1>=max) remaining=List.of();
        p.put("alternates",TeamCandidates.picks(remaining).stream().map(a->Map.of("slot",a.slot(),"agentId",a.agentId())).toList());
        p.put("enabled",!remaining.isEmpty()); p.put("maxChanges",remaining.isEmpty()?0:max);
        return new Policy(Map.copyOf(p),remaining);
    }
    static String commitment(Current c,Frozen next,List<String> failed,List<Access> access,String id,String disposition) {
        var r=c.run();
        return digest(List.of("SWAP_1",c.scope(),id,r.planId(),c.frozen().planDigest(),r.generation(),r.controlVersion(),
                r.assignmentRevision(),r.replacementVersion(),r.changes(),r.reserveTransactionId(),r.allocationRevision(),
                r.allocationDigest(),r.grantId(),r.grantVersion(),failed,c.refs(),next.planId(),next.planDigest(),
                next.quote(),next.authorityDigest(),TeamPlans.bindings(next.targets()),next.plan(),access,disposition));
    }
}
