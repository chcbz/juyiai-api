package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.team.TeamScope;
import cn.jia.agent.team.TeamState.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;

/** Only discovery is outside S. Neither discovery nor a wakeup is authority to execute. */
@Component
public class DispatchStore {
    private static final String S="tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?";
    record Wake(TeamScope scope,String planId,long generation,long at) {}
    record Attempt(String node,String work,int number,String execution,String runId,long generation,String phase,long version,long wake) {}
    record Due(TeamScope scope,String execution,long version,String phase,long at) {}
    private final JdbcTemplate db;
    public DispatchStore(JdbcTemplate db) { this.db=db; }

    List<Wake> runs(String tenant,String client,long now,int limit) {
        return db.query("SELECT owner_jiacn,task_id,plan_id,generation,next_wake_at FROM agent_team_run "
                +"WHERE tenant_id=? AND client_id=? AND hold_state='HELD' AND next_wake_at<=? AND initialized=1 "
                +"AND blocked_reason<>'GRANT_REVOKED' ORDER BY next_wake_at,owner_jiacn,task_id LIMIT ?",
                (r,i)->new Wake(new TeamScope(tenant,client,r.getString(1),r.getString(2)),r.getString(3),r.getLong(4),r.getLong(5)),
                tenant,client,now,limit);
    }
    List<Due> attempts(String tenant,String client,String phase,long now,int limit) {
        return db.query("SELECT owner_jiacn,task_id,execution_id,version,next_wake_at FROM agent_team_attempt "
                +"WHERE tenant_id=? AND client_id=? AND phase=? AND next_wake_at<=? AND active=1 "
                +"ORDER BY next_wake_at,execution_id LIMIT ?",
                (r,i)->new Due(new TeamScope(tenant,client,r.getString(1),r.getString(2)),r.getString(3),r.getLong(4),phase,r.getLong(5)),
                tenant,client,phase,now,limit);
    }
    private static Object[] args(TeamScope s,Object... tail) {
        List<Object> values=new ArrayList<>(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId()));
        values.addAll(Arrays.asList(tail));
        return values.toArray();
    }
    private void change(String sql,Object... values) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource()))
                || db.update(sql,values)!=1) throw stale();
    }
    /** Scheduling metadata is not a visible event; compare the current run under the root lock. */
    void schedule(Current c,long at) {
        var s=c.scope(); var r=c.run();
        if (at!=r.nextWakeAt()) change("UPDATE agent_team_run SET next_wake_at=? WHERE "+S
                +" AND plan_id=? AND generation=? AND event_version=? AND next_wake_at=?",at,s.tenantId(),s.clientId(),
                s.ownerJiacn(),s.taskId(),r.planId(),r.generation(),r.eventVersion(),r.nextWakeAt());
    }
    List<Attempt> active(TeamScope s) {
        return db.query("SELECT node_id,work_item_id,attempt_no,execution_id,run_id,generation,phase,version,next_wake_at "
                +"FROM agent_team_attempt WHERE "+S+" AND active=1 ORDER BY work_item_id FOR UPDATE",
                (r,i)->new Attempt(r.getString(1),r.getString(2),r.getInt(3),r.getString(4),r.getString(5),r.getLong(6),
                        r.getString(7),r.getLong(8),r.getLong(9)),args(s));
    }
    /** An adapter returning is not itself a receipt. Require a fenced persisted outcome. */
    String outcome(TeamScope s,Attempt a) {
        var outcomes=db.query("SELECT phase FROM agent_team_attempt WHERE "+S
                +" AND work_item_id=? AND attempt_no=? AND execution_id=? AND run_id=? AND generation=? AND node_id=?"
                +" AND version>? AND ((active=0 AND phase IN ('ADOPTED','SUBMITTED')) OR (active=1 AND phase='REJECTED')) FOR UPDATE",
                (r,i)->r.getString(1),args(s,a.work(),a.number(),a.execution(),a.runId(),a.generation(),a.node(),a.version()));
        if (outcomes.size()!=1) throw unavailable();
        return outcomes.getFirst();
    }
    void retire(TeamScope s,Attempt a) {
        change("UPDATE agent_team_attempt SET active=0,version=version+1 WHERE "+S
                +" AND work_item_id=? AND attempt_no=? AND execution_id=? AND run_id=? AND generation=? AND node_id=?"
                +" AND phase=? AND version=? AND active=1",args(s,a.work(),a.number(),a.execution(),a.runId(),a.generation(),a.node(),a.phase(),a.version()));
    }
    void defer(Due hint,long at) {
        var s=hint.scope();
        change("UPDATE agent_team_attempt SET next_wake_at=? WHERE "+S
                +" AND execution_id=? AND phase=? AND version=? AND next_wake_at=? AND active=1",at,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),
                hint.execution(),hint.phase(),hint.version(),hint.at());
    }
    boolean alreadyRetried(TeamScope s,String node) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM agent_team_attempt WHERE "+S
                +" AND node_id=? AND phase='NOT_STARTED' AND active=0)",Boolean.class,args(s,node)));
    }
    int revisions(TeamScope s) {
        return Objects.requireNonNull(db.queryForObject("SELECT COUNT(*) FROM agent_team_basis WHERE "+S
                +" AND kind='REVISION_ROUND'",Integer.class,args(s)));
    }
}
