package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.entity.AgentTaskWorkItemEntity;
import cn.jia.agent.service.impl.team.core.TeamJson;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;

/** Current-generation view. Historical physical rows only count against capacity. */
final class DispatchGraph {
    final Current current;
    final int size;
    final Map<String,AgentTaskWorkItemEntity> items=new TreeMap<>();

    DispatchGraph(Current c,List<AgentTaskWorkItemEntity> history) {
        current=c;
        size=history.size();
        if (size>500) throw unavailable();
        var byId=new HashMap<String,AgentTaskWorkItemEntity>();
        var s=c.scope();
        for (var w:history) {
            if (!s.tenantId().equals(w.getTenantId()) || !s.clientId().equals(w.getClientId())
                    || !s.ownerJiacn().equals(w.getOwnerJiacn()) || !s.taskId().equals(w.getTaskId())
                    || !TeamState.WORK_TYPE.equals(w.getWorkType()) || byId.put(w.getWorkItemId(),w)!=null) throw unavailable();
        }
        for (var n:c.frozen().plan().nodes()) {
            var ref=c.ref(n.nodeId());
            var w=byId.remove(ref.workItemId());
            var dependencies=n.upstream().stream().map(e->c.ref(e.nodeId()).workItemId()).distinct().sorted().toList();
            if (w==null || !Boolean.TRUE.equals(w.getRequiredItem()) || w.getVersion()==null || w.getVersion()<0
                    || !c.frozen().target(n.slot()).executor().agentId().equals(w.getAssigneeAgentId())
                    || !dependencies.equals(Arrays.asList(TeamJson.read(w.getDependencyJson(),String[].class)))
                    || !Set.of("pending","ready","claimed","running","submitted","completed","failed").contains(w.getStatus())
                    || w.getAttemptCount()==null || w.getAttemptCount()<0 || w.getMaxAttempts()==null || w.getMaxAttempts()<1
                    || w.getAttemptCount()>w.getMaxAttempts() || ref.reusedFromGeneration()<0
                    || ref.reusedFromGeneration()>=c.run().generation() || ref.reusedFromGeneration()!=0 && ref.adoptedVersion().isBlank()
                    || "completed".equals(w.getStatus()) != hasAdoption(ref)) throw unavailable();
            items.put(n.nodeId(),w);
        }
        if (byId.values().stream().anyMatch(w->!Set.of("completed","failed","cancelled").contains(w.getStatus()))) throw unavailable();
    }

    private static boolean hasAdoption(NodeRef ref) { return !ref.adoptedVersion().isBlank(); }
    List<String> failed() {
        return items.keySet().stream().filter(id->"failed".equals(items.get(id).getStatus())).toList();
    }
    boolean dependenciesMet(String id) {
        return current.frozen().plan().node(id).upstream().stream().allMatch(edge->
                "completed".equals(items.get(edge.nodeId()).getStatus()) && !current.ref(edge.nodeId()).adoptedVersion().isBlank());
    }
    boolean drained(Set<String> changed,boolean revision) {
        for (var entry:items.entrySet()) {
            String id=entry.getKey(), status=entry.getValue().getStatus();
            if (!changed.contains(id)) {
                if (!"completed".equals(status)) return false;
            } else if (revision) {
                boolean sink="FINAL".equals(current.frozen().plan().node(id).kind());
                if (!(sink?"submitted":"completed").equals(status)) return false;
            } else if (!Set.of("pending","ready","failed").contains(status)) return false;
        }
        return true;
    }
    static Set<String> closure(TeamPlan plan,Collection<String> seeds) {
        var result=new TreeSet<>(seeds);
        require(result.size()==seeds.size() && plan.nodes().stream().map(TeamPlan.Node::nodeId).toList().containsAll(result));
        int before;
        do {
            before=result.size();
            for (var node:plan.nodes()) if (node.upstream().stream().anyMatch(e->result.contains(e.nodeId()))) result.add(node.nodeId());
        } while (before!=result.size());
        return result;
    }
    static List<String> order(TeamPlan plan,Map<String,Long> ready) {
        var remaining=new HashMap<String,Integer>();
        for (var n:plan.nodes()) length(plan,n.nodeId(),remaining);
        return ready.keySet().stream().sorted(Comparator.<String>comparingInt(remaining::get).reversed()
                .thenComparingLong(ready::get).thenComparing(Comparator.naturalOrder())).toList();
    }
    private static int length(TeamPlan plan,String id,Map<String,Integer> memo) {
        if (memo.containsKey(id)) return memo.get(id);
        int longest=1;
        for (var n:plan.nodes()) if (n.upstream().stream().anyMatch(e->id.equals(e.nodeId())))
            longest=Math.max(longest,1+length(plan,n.nodeId(),memo));
        memo.put(id,longest);
        return longest;
    }
}
