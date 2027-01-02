package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchStore.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;

/** Each claim and each attempt recovery gets its own root transaction. A denied sibling must not
 * roll back a valid claim. A hint conveys neither a grant nor a version fence for its siblings. */
@Service
public class TeamDispatchPump {
    static final List<String> PHASES=List.of("STAGED","FAILED","REJECTED","NOT_STARTED","WITHDRAWN",
            "CLAIMED","LEASED","RESERVED","STARTED","RECONCILING");
    private static final Set<String> PRE_CALL=Set.of("CLAIMED","LEASED","RESERVED");
    private final TeamAuthority authority;
    private final TeamPolicy policy;
    private final TeamStore store;
    private final DispatchStore rows;
    private final DispatchWork work;
    private final long leaseMs;
    public TeamDispatchPump(TeamAuthority authority,TeamPolicy policy,TeamStore store,DispatchStore rows,DispatchWork work,
                     @Value("${cyf.team.claim-lease-ms:60000}") long leaseMs) {
        this.authority=authority; this.policy=policy; this.store=store; this.rows=rows; this.work=work;
        if (leaseMs<=0) throw new IllegalArgumentException("Invalid team claim lease");
        this.leaseMs=leaseMs;
    }
    record Batch(List<String> nodes,List<Due> withdrawals,boolean swap) {
        static final Batch EMPTY=new Batch(List.of(),List.of(),false);
    }
    private boolean current(Wake hint,Current c) {
        var r=c.run();
        return r.initialized() && r.generation()==hint.generation() && r.planId().equals(hint.planId())
                && "HELD".equals(r.holdState()) && !"GRANT_REVOKED".equals(r.blockedReason());
    }
    private boolean launching(Run r) { return !r.paused() && policy.dispatchEnabled(); }
    private Set<String> blocked(Current c) {
        return authority.pending(c.scope(),c.run().generation())
                .map(q->DispatchGraph.closure(c.frozen().plan(),q.affectedNodeIds())).orElse(Set.of());
    }
    private static boolean open(AgentTaskMetaEntity root) {
        return Set.of("assigned","running","blocked").contains(root.getRewardStatus());
    }
    private void event(Current c,String kind,String ref,long wake) {
        var r=c.run();
        var next=new Run(r.planId(),r.generation(),r.assignmentRevision(),r.grantId(),r.grantVersion(),r.controlVersion(),
                Math.incrementExact(r.eventVersion()),r.paused(),r.initialized(),r.replacementEnabled(),r.changes(),r.replacementVersion(),
                r.reserveTransactionId(),r.allocationRevision(),r.allocationDigest(),r.holdState(),r.blockedReason(),wake);
        authority.advance(c.scope(),r,next,kind,ref);
    }
    private void block(AgentTaskMetaEntity root,Current c,String reason,long wake) {
        var r=c.run();
        if ("blocked".equals(root.getRewardStatus()) && reason.equals(r.blockedReason())) {
            rows.schedule(c,wake); return;
        }
        work.status(c.scope(),root,"blocked");
        authority.advance(c.scope(),r,r.controls(r.paused(),true,r.replacementEnabled(),reason,wake),"BLOCKED",reason);
    }
    Batch prepare(Wake hint) {
        return authority.locked(hint.scope(),(root,c)->{
            var r=c.run(); long now=System.currentTimeMillis();
            if (!current(hint,c) || r.nextWakeAt()!=hint.at() || hint.at()>now) return Batch.EMPTY;
            if (!open(root)) { rows.schedule(c,Long.MAX_VALUE); return Batch.EMPTY; }
            authority.active(c);
            var g=work.graph(c); var active=active(g);
            if (!launching(r)) {
                rows.schedule(c,now+5000);
                return new Batch(List.of(),active.stream().filter(a->PRE_CALL.contains(a.phase()))
                        .map(a->new Due(c.scope(),a.execution(),a.version(),a.phase(),a.wake())).toList(),false);
            }
            var plan=c.frozen().plan(); var blocked=blocked(c);
            Map<String,Long> ready=new HashMap<>(); String unlocked=null;
            for (var entry:g.items.entrySet()) {
                String node=entry.getKey(); var w=entry.getValue();
                if (blocked.contains(node) || !g.dependenciesMet(node)) continue;
                if ("pending".equals(w.getStatus())) {
                    if ("FINAL".equals(plan.node(node).kind()) && policy.provider(Close.class).askIfNeeded(c)) {
                        // Publish the question and block together. A later poll must not stale the owner's answer.
                        work.status(c.scope(),root,"blocked");
                        return Batch.EMPTY;
                    }
                    work.unlock(c.scope(),w,now); ready.put(node,now); unlocked=node;
                } else if ("ready".equals(w.getStatus())) ready.put(node,w.getUpdateTime());
            }
            if (ready.isEmpty() && active.isEmpty()) {
                var failed=g.failed(); var changed=DispatchGraph.closure(plan,failed);
                boolean drained=!failed.isEmpty() && g.drained(changed,false) && blocked.isEmpty();
                boolean capacity=g.size+changed.size()<=500;
                String reason=!blocked.isEmpty()?"QUESTION":drained?(capacity?"FAILED":"TEAM_LIMIT"):"DEPENDENCY";
                block(root,c,reason,now+5000);
                return new Batch(List.of(),List.of(),drained && capacity && r.replacementEnabled());
            }
            if (unlocked!=null) event(c,"READY",unlocked,now+2000);
            else rows.schedule(c,now+2000);
            return active.size()>=plan.parallelism()?Batch.EMPTY:new Batch(DispatchGraph.order(plan,ready),List.of(),false);
        });
    }
    private List<Attempt> active(DispatchGraph g) {
        var active=rows.active(g.current.scope());
        for (var a:active) {
            var w=g.items.get(a.node());
            if (w==null || !a.work().equals(w.getWorkItemId()) || a.generation()!=g.current.run().generation()
                    || a.number()!=w.getAttemptCount() || !Set.of("claimed","running").contains(w.getStatus())
                    || !PHASES.contains(a.phase()) || !TeamPlan.id(a.execution()) || !TeamPlan.id(a.runId())) throw unavailable();
        }
        if (active.size()!=g.items.values().stream().filter(w->Set.of("claimed","running").contains(w.getStatus())).count()) throw unavailable();
        return active;
    }
    enum ClaimResult { CLAIMED, BUSY, SKIPPED }
    // requireTarget locks the canonical identity after the task root. Read the
    // previous holder's commit after that wait, not the earlier task snapshot.
    @Transactional(isolation=Isolation.READ_COMMITTED,rollbackFor=Exception.class)
    public ClaimResult claim(Wake hint,String node) {
        return authority.locked(hint.scope(),(root,c)->{
            var s=c.scope(); var r=c.run();
            if (!current(hint,c) || !open(root) || !launching(r) || blocked(c).contains(node)) return ClaimResult.SKIPPED;
            authority.active(c);
            var plan=c.frozen().plan(); var ref=c.ref(node); var target=c.frozen().target(plan.node(node).slot());
            var g=work.graph(c); var w=g.items.get(node);
            if (!"ready".equals(w.getStatus()) || !g.dependenciesMet(node) || active(g).size()>=plan.parallelism()) return ClaimResult.SKIPPED;
            if (!target.equals(authority.requireTarget(s,r.planId(),r.generation(),node,ref.workItemId(),target.executor(),true))) throw stale();
            var gateway=policy.provider(Native.class);
            if (gateway.busy(target.executor())) return ClaimResult.BUSY;
            if (gateway.eligibility(c,node)!=Eligibility.READY) return ClaimResult.SKIPPED;
            long now=System.currentTimeMillis();
            var claim=work.claim(s,node,w,Math.addExact(now,leaseMs));
            gateway.enqueue(c,claim);
            if (rows.active(s).stream().noneMatch(a->a.node().equals(node) && a.work().equals(ref.workItemId())
                    && a.number()==claim.attemptNo() && a.execution().equals(claim.executionId()) && a.runId().equals(claim.runId())
                    && a.generation()==r.generation() && "CLAIMED".equals(a.phase()))) throw unavailable();
            if ("blocked".equals(root.getRewardStatus())) {
                work.status(s,root,"running");
                var reason=blocked(c).isEmpty()?"":"QUESTION";
                authority.advance(s,r,r.controls(false,true,r.replacementEnabled(),reason,now+2000),"READY",node);
            } else event(c,"READY",node,now+2000);
            return ClaimResult.CLAIMED;
        });
    }
    void waiting(Wake hint) {
        authority.locked(hint.scope(),(root,c)->{
            if (current(hint,c) && open(root) && launching(c.run()) && active(work.graph(c)).isEmpty()
                    && blocked(c).isEmpty()) block(root,c,"NOT_ELIGIBLE",System.currentTimeMillis()+5000);
            return null;
        });
    }
    void swap(Wake hint) {
        authority.locked(hint.scope(),(root,c)->{
            var r=c.run();
            if (!current(hint,c) || !"blocked".equals(root.getRewardStatus()) || !launching(r) || !r.replacementEnabled()
                    || !blocked(c).isEmpty() || authority.delivery(c.scope(),r.generation()).isPresent()) return null;
            authority.active(c);
            var g=work.graph(c); var failed=g.failed();
            if (failed.isEmpty() || !active(g).isEmpty() || !g.drained(DispatchGraph.closure(c.frozen().plan(),failed),false)) return null;
            boolean replaced=policy.provider(Swap.class).automatic(c,failed);
            var next=store.run(c.scope());
            if (!replaced) {
                if (!r.equals(next)) throw unavailable();
            } else if (next==null || next.generation()!=Math.incrementExact(r.generation()) || r.planId().equals(next.planId())
                    || next.assignmentRevision()<=r.assignmentRevision() || next.allocationRevision()<=r.allocationRevision()
                    || !next.reserveTransactionId().equals(r.reserveTransactionId()) || !"HELD".equals(next.holdState())) throw unavailable();
            return null;
        });
    }
    private static boolean matches(Due due,Attempt a) {
        return due.execution().equals(a.execution()) && due.version()==a.version() && due.phase().equals(a.phase()) && due.at()==a.wake();
    }
    void reconcile(Due due) {
        authority.locked(due.scope(),(root,c)->{
            var s=c.scope(); var r=c.run();
            if (!open(root) || !r.initialized() || !"HELD".equals(r.holdState())) return null;
            authority.active(c);
            var g=work.graph(c);
            var a=active(g).stream().filter(v->matches(due,v)).findFirst().orElse(null);
            if (a==null || due.at()>System.currentTimeMillis() && (launching(r) || !PRE_CALL.contains(a.phase()))) return null;
            switch (a.phase()) {
                case "STAGED" -> {
                    var target=c.frozen().target(c.frozen().plan().node(a.node()).slot());
                    if (!target.equals(authority.requireTarget(s,r.planId(),r.generation(),a.node(),a.work(),target.executor(),false))) throw stale();
                    policy.provider(Close.class).consume(c,a.execution());
                    String outcome=rows.outcome(s,a);
                    if (!"REJECTED".equals(outcome)) {
                        boolean sink="FINAL".equals(c.frozen().plan().node(a.node()).kind());
                        if (sink) {
                            if (!"SUBMITTED".equals(outcome) || authority.delivery(s,r.generation()).isEmpty()) throw unavailable();
                        } else if (!"ADOPTED".equals(outcome) || store.refs(s,r.generation()).stream().noneMatch(ref->
                                a.node().equals(ref.nodeId()) && a.work().equals(ref.workItemId()) && !ref.adoptedVersion().isBlank()))
                            throw unavailable();
                    }
                }
                case "NOT_STARTED","WITHDRAWN","FAILED","REJECTED" -> {
                    var w=g.items.get(a.node()); boolean withdrawn="WITHDRAWN".equals(a.phase());
                    boolean retry=withdrawn || "NOT_STARTED".equals(a.phase()) && !rows.alreadyRetried(s,a.node())
                            && w.getAttemptCount()<w.getMaxAttempts();
                    rows.retire(s,a);
                    work.finish(s,w,retry?"ready":"failed",withdrawn);
                    event(c,retry?"READY":"BLOCKED",a.node(),System.currentTimeMillis());
                }
                default -> {
                    policy.provider(Native.class).reconcile(c,a.execution());
                    if (due.at()<=System.currentTimeMillis() && rows.active(s).stream().anyMatch(v->matches(due,v)))
                        rows.defer(due,System.currentTimeMillis()+5000);
                }
            }
            return null;
        });
    }
    void defer(Due due) {
        authority.locked(due.scope(),(root,c)->{
            if (open(root) && "HELD".equals(c.run().holdState()) && rows.active(due.scope()).stream().anyMatch(a->
                    matches(due,a) && a.generation()==c.run().generation() && c.ref(a.node()).workItemId().equals(a.work())))
                rows.defer(due,System.currentTimeMillis()+30000);
            return null;
        });
    }
    void defer(Wake hint) {
        authority.locked(hint.scope(),(root,c)->{
            if (current(hint,c) && c.run().nextWakeAt()==hint.at()) rows.schedule(c,System.currentTimeMillis()+30000);
            return null;
        });
    }
}
