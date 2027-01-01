package cn.jia.agent.service.impl.team.nativeexec;

import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.Claim;
import cn.jia.agent.team.TeamScope;
import cn.jia.agent.team.TeamState.Executor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;
import static cn.jia.agent.team.TeamJson.*;
import static cn.jia.agent.team.TeamFailure.*;

/** One row is the child grant, native inbox and independently fenced native lease.
 * Never enqueue a skill/v6 conversation or make an additional active parent grant. */
final class NativeAttempts {
    record Child(TeamScope scope, String plan, long generation, String parent, long parentVersion,
                 long assignment, String slot, Executor actor, long policyRevision, String capability,
                 String route, Claim claim, String commandId, String messageId, long workEpoch,
                 String workHash, long nativeEpoch, long hardUntil, long reserve, String inputs,
                 String planDigest, List<String> actions) {
        @Override public String toString() { return "Child[private]"; }
    }
    static final class Binding {
        public Child child;
        public String digest="", boot="", tokenHash="", admission="";
        public long workUntil, nativeUntil, workVersion, started;
        long expiry() {
            long stop=started==0?child.hardUntil():Math.min(child.hardUntil(),started+30000);
            return Math.min(stop,Math.min(workUntil,nativeUntil));
        }
        void revoke() { tokenHash=""; }
        @Override public String toString() { return "Binding[private]"; }
    }
    record Row(TeamScope scope, String execution, String run, String node, String work, int number, long generation,
               String phase, boolean active, long version, Binding binding, NativeWire.Journal journal) {
        @Override public String toString() { return "Attempt[private]"; }
    }
    record Hint(TeamScope scope,String execution,String run) {}
    static TeamFailure expired() { return new TeamFailure("STALE_EXECUTION"); }
    static void check(boolean condition) { if (!condition) throw expired(); }
    private final JdbcTemplate db;
    NativeAttempts(JdbcTemplate db) { this.db=db; }
    private static final String S="tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?";
    private void transaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource()))) throw unavailable();
    }
    // Exact actor and partition precede LIMIT, including the case of a shared provider account.
    private static final String AGENT="tenant_id=? AND client_id=? AND JSON_UNQUOTE(JSON_EXTRACT(binding_json,'$.child.actor.agentId')) COLLATE utf8mb4_0900_bin=? ";
    private static final String ACTOR=AGENT
            +"AND JSON_UNQUOTE(JSON_EXTRACT(binding_json,'$.child.actor.ownerJiacn')) COLLATE utf8mb4_0900_bin=? ";
    // Capacity follows the partition's canonical Agent across orders and bindings.
    // Never lock another task's rows or expose its owner, task or command.
    boolean busy(Executor actor) {
        transaction();
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM agent_team_attempt WHERE "+AGENT
                +"AND active=1 AND phase IN ('CLAIMED','LEASED','RESERVED','STARTED','RECONCILING'))",
                Boolean.class,actor.tenantId(),actor.clientId(),actor.agentId()));
    }
    List<Hint> inbox(String t,String c,String agent,String provider,Set<String> templates) {
        if (templates.isEmpty()) return List.of();
        var args=new ArrayList<Object>(List.of(t,c,agent,provider,System.currentTimeMillis()));
        args.addAll(templates);
        // Only the signed generation's frozen template selects inbox slots. Access still rechecks the locked plan.
        return db.query("SELECT a.owner_jiacn,a.task_id,a.execution_id,a.run_id FROM agent_team_attempt a "
                +"JOIN agent_team_run r USING (tenant_id,client_id,owner_jiacn,task_id,generation) "
                +"JOIN agent_team_plan p USING (tenant_id,client_id,owner_jiacn,task_id,plan_id) WHERE "+ACTOR
                +"AND a.active=1 AND a.phase='CLAIMED' AND a.next_wake_at>? "
                +"AND r.plan_id=JSON_UNQUOTE(JSON_EXTRACT(a.binding_json,'$.child.plan')) COLLATE utf8mb4_0900_bin "
                +"AND JSON_UNQUOTE(JSON_EXTRACT(p.frozen_json,'$.plan.template')) COLLATE utf8mb4_0900_bin IN ("
                +String.join(",",Collections.nCopies(templates.size(),"?"))+") ORDER BY a.next_wake_at,a.execution_id LIMIT 16",
                (r,i)->new Hint(new TeamScope(t,c,r.getString(1),r.getString(2)),r.getString(3),r.getString(4)),args.toArray());
    }
    Hint locate(String t,String c,String agent,String provider,String execution,String run) {
        var hints=db.query("SELECT owner_jiacn,task_id FROM agent_team_attempt WHERE "+ACTOR+"AND execution_id=? AND run_id=?",
                (r,i)->new Hint(new TeamScope(t,c,r.getString(1),r.getString(2)),execution,run),t,c,agent,provider,execution,run);
        if (hints.size()!=1) throw missing();
        return hints.getFirst();
    }
    List<String> active(TeamScope s) {
        transaction();
        return db.query("SELECT execution_id FROM agent_team_attempt WHERE "+S+" AND active=1 ORDER BY work_item_id FOR UPDATE",
                (r,i)->r.getString(1),s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId());
    }
    Row lock(TeamScope s,String execution) {
        transaction();
        var rows=db.query("SELECT * FROM agent_team_attempt WHERE "+S+" AND execution_id=? FOR UPDATE",
                (r,i)->new Row(s,execution,r.getString("run_id"),r.getString("node_id"),r.getString("work_item_id"),r.getInt("attempt_no"),
                        r.getLong("generation"),r.getString("phase"),r.getBoolean("active"),r.getLong("version"),
                        read(r.getString("binding_json"),Binding.class),read(r.getString("evidence_json"),NativeWire.Journal.class)),
                s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),execution);
        if (rows.size()!=1) throw missing();
        return rows.getFirst();
    }
    void insert(Binding b) {
        transaction();
        var child=b.child; var s=child.scope(); var a=child.claim();
        check(db.update("INSERT INTO agent_team_attempt (tenant_id,client_id,owner_jiacn,task_id,work_item_id,attempt_no,execution_id,run_id,"
                +"generation,node_id,phase,active,version,binding_json,evidence_json,next_wake_at) VALUES (?,?,?,?,?,?,?,?,?,?,'CLAIMED',1,1,?,?,?)",
                s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),a.workItemId(),a.attemptNo(),a.executionId(),a.runId(),child.generation(),
                a.nodeId(),canonical(b),canonical(new NativeWire.Journal()),a.leaseUntil())==1);
    }
    void save(Row row,String phase,boolean active,long wake) {
        transaction(); var s=row.scope();
        check(db.update("UPDATE agent_team_attempt SET phase=?,active=?,version=version+1,binding_json=?,evidence_json=?,next_wake_at=? WHERE "+S
                +" AND execution_id=? AND run_id=? AND generation=? AND node_id=? AND work_item_id=? AND attempt_no=? AND active=1 AND version=? AND phase=?",
                phase,active,canonical(row.binding()),canonical(row.journal()),wake,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),row.execution(),
                row.run(),row.generation(),row.node(),row.work(),row.number(),row.version(),row.phase())==1);
    }
}
