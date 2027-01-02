package cn.jia.economy.team;

import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.exception.EconomyPostingException;
import cn.jia.economy.task.TaskBillingException;
import cn.jia.economy.task.TaskBillingService.Task;
import cn.jia.economy.task.TeamBilling;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Objects;

import static cn.jia.economy.team.TeamStore.*;
import static java.math.BigDecimal.valueOf;

/** Usage is not WEN. Mutations take S (caller), then the shared scope policy, then the
 * per-task facts and original UTC day. No transaction spans an actual gateway call. */
@Service
@Profile("!prod & !production")
@ConditionalOnProperty(name="economy.team.isolated-enabled",havingValue="true")
@Transactional(propagation=Propagation.MANDATORY,rollbackFor=Exception.class)
public class TeamUsageService implements TeamBilling.Usage {
    private final JdbcTemplate db;
    private final EconomyPreviewGate gate;
    private final Clock clock;
    private final boolean receiptRequired;

    @Autowired public TeamUsageService(JdbcTemplate jdbc,EconomyPreviewGate gate) {
        this(jdbc,gate,false);
    }
    public TeamUsageService(JdbcTemplate db,EconomyPreviewGate gate,boolean receiptRequired) {
        this(db,gate,Clock.systemUTC(),receiptRequired);
    }
    TeamUsageService(JdbcTemplate jdbc,EconomyPreviewGate gate,Clock clock) {
        this(jdbc,gate,clock,false);
    }
    TeamUsageService(JdbcTemplate jdbc,EconomyPreviewGate gate,Clock clock,boolean receiptRequired) {
        this.db=jdbc;
        this.gate=gate;
        this.clock=clock;
        this.receiptRequired=receiptRequired;
    }

    private record Day(BigDecimal pending,BigDecimal spent) {}
    record Use(String owner,String task,long revision,boolean last,LocalDate day,long amount,String state,Long actual,
               boolean receiptRequired) {}
    static Use usage(TeamStore s,String id) {
        TeamPrice.id(id);
        var rows = s.db.query("SELECT u.*,m.execution_id AS metered FROM economy_team_usage u"
                        + " LEFT JOIN economy_team_meter_required m USING (tenant_id,client_id,execution_id)"
                        + " WHERE " + SCOPE + " AND execution_id=? FOR UPDATE",
                (r,i)->new Use(r.getString("owner_jiacn"),r.getString("task_id"),r.getLong("allocation_revision"),
                        r.getInt("final_node")==1,r.getObject("utc_day",LocalDate.class),r.getLong("reserved_micros"),
                        r.getString("state"),r.getObject("actual_micros",Long.class),r.getString("metered")!=null),
                s.tenant,s.client,id);
        if (rows.isEmpty()) return null;
        var u = rows.getFirst();
        conflict(s.task.ownerJiacn().equals(u.owner()) && s.task.taskId().equals(u.task()));
        return u;
    }

    private Headroom headroom(TeamStore s,Control policy,LocalDate day,boolean last,long amount,boolean locked) {
        policy.requireLimits();
        if (!policy.dispatch() || policy.tripped() || amount<=0) return Headroom.UNAVAILABLE;
        if (amount>policy.callLimit()) return Headroom.EXCEEDED;
        String lock = locked ? " FOR UPDATE" : "";
        var rows = db.query("SELECT reserved_micros,actual_micros FROM economy_team_usage WHERE " + ROOT + lock,
                (r,i)->valueOf(r.getObject(2,Long.class)==null ? r.getLong(1) : r.getLong(2)),
                s.tenant,s.client,s.task.ownerJiacn(),s.task.taskId());
        // A FINAL reservation spends the protected slice, not a second copy of it.
        BigDecimal required = valueOf(amount).add(valueOf(last ? 0 : policy.finalFloor()));
        if (rows.stream().reduce(required,BigDecimal::add).compareTo(valueOf(policy.taskLimit()))>0) return Headroom.EXCEEDED;
        var days = db.query("SELECT pending_micros,spent_micros FROM economy_team_day WHERE " + SCOPE + " AND utc_day=?" + lock,
                (r,i)->new Day(r.getBigDecimal(1),r.getBigDecimal(2)),s.tenant,s.client,day);
        var totals = days.isEmpty() ? new Day(BigDecimal.ZERO,BigDecimal.ZERO) : days.getFirst();
        if (totals.pending().signum()<0 || totals.spent().signum()<0) return Headroom.UNAVAILABLE;
        return totals.spent().add(totals.pending()).add(required).compareTo(valueOf(policy.dailyLimit()))<=0
                ? Headroom.AVAILABLE : Headroom.EXCEEDED;
    }

    @Override @Transactional(propagation=Propagation.MANDATORY,readOnly=true)
    public Headroom headroom(Task task,boolean finalNode,long amount) {
        try {
            var s = new TeamStore(db,gate,task,true);
            var policy = s.control("");
            var quotes = db.query("SELECT quote_id FROM economy_task_charge WHERE " + ROOT + " AND state='HELD'",
                    (r,i)->r.getString(1),s.tenant,s.client,task.ownerJiacn(),task.taskId());
            if (quotes.size()!=1 || quotes.getFirst()==null || !quotes.getFirst().startsWith("tq_team_")) return Headroom.UNAVAILABLE;
            return headroom(s,policy,LocalDate.now(clock),finalNode,amount,false);
        } catch (TaskBillingException | EconomyPostingException denied) { return Headroom.UNAVAILABLE; }
    }

    @Override public void reserve(Task task,String executionId,boolean finalNode,long amount) {
        var s = new TeamStore(db,gate,task);
        var policy = s.control(true);
        var c = s.lockCharge();
        conflict("HELD".equals(c.state()));
        long revision = s.allocation(c).revision();
        var prior = usage(s,executionId);
        if (prior!=null) {
            conflict(prior.revision()==revision && prior.last()==finalNode && prior.amount()==amount);
            return;
        }
        LocalDate day = LocalDate.now(clock);
        conflict(headroom(s,policy,day,finalNode,amount,true)==Headroom.AVAILABLE);
        db.update("INSERT INTO economy_team_day(tenant_id,client_id,utc_day,pending_micros,spent_micros) VALUES(?,?,?,?,0)"
                + " ON DUPLICATE KEY UPDATE pending_micros=pending_micros+?",s.tenant,s.client,day,amount,amount);
        s.write("INSERT INTO economy_team_usage(tenant_id,client_id,owner_jiacn,task_id,execution_id,allocation_revision,"
                + "final_node,utc_day,reserved_micros,state) VALUES(?,?,?,?,?,?,?,?,?,'RESERVED')",s.tenant,s.client,
                task.ownerJiacn(),task.taskId(),executionId,revision,finalNode ? 1 : 0,day,amount);
        if (receiptRequired) s.write("INSERT INTO economy_team_meter_required(tenant_id,client_id,execution_id)"
                + " VALUES(?,?,?)",s.tenant,s.client,executionId);
    }

    @Override public boolean consume(Task task,String executionId) {
        var s = new TeamStore(db,gate,task);
        var policy = s.control(true);
        var c = s.lockCharge();
        if (!policy.dispatch() || policy.tripped() || !"HELD".equals(c.state())) return false;
        policy.requireLimits();
        var u = usage(s,executionId);
        if (u==null || !"RESERVED".equals(u.state()) || u.revision()!=s.allocation(c).revision()
                || u.amount()>policy.callLimit()) return false;
        return db.update("UPDATE economy_team_usage SET state='STARTED' WHERE " + ROOT
                + " AND execution_id=? AND state='RESERVED'",s.tenant,s.client,task.ownerJiacn(),task.taskId(),executionId)==1;
    }

    @Override public void staged(Task task,String executionId) {
        var s = new TeamStore(db,gate,task);
        s.control(true);
        var u = usage(s,executionId);
        conflict(u!=null);
        if (!u.receiptRequired()) {
            reconcileLocked(s,executionId,u,0,false);
            return;
        }
        // Runtime owns the staged result. Pending usage stays STARTED until the meter settles it.
        if ("STARTED".equals(u.state()) && u.actual()==null) return;
        conflict("SETTLED".equals(u.state()) && u.actual()!=null && u.actual()>0);
        s.one("SELECT 1 FROM economy_team_meter_receipt WHERE " + ROOT
                + " AND execution_id=? AND actual_micros=? FOR SHARE",(r,i)->r.getInt(1),
                s.tenant,s.client,task.ownerJiacn(),task.taskId(),executionId,u.actual());
    }

    @Override public void reconcile(Task task,String executionId,long actual,boolean provenNotStarted) {
        var s = new TeamStore(db,gate,task);
        conflict(actual==0);
        s.control(true);
        reconcileLocked(s,executionId,usage(s,executionId),actual,provenNotStarted);
    }

    /** Caller holds control and the original usage row. No current charge or dispatch gate here. */
    static void reconcileLocked(TeamStore s,String executionId,Use u,long actual,boolean provenNotStarted) {
        conflict(u!=null);
        if (provenNotStarted || !u.receiptRequired()) conflict(actual==0);
        else conflict(actual>0);
        String terminal = provenNotStarted ? "VOID" : "SETTLED";
        if (terminal.equals(u.state())) {
            conflict(Objects.equals(u.actual(),actual));
            return;
        }
        conflict(u.actual()==null && (provenNotStarted ? "RESERVED" : "STARTED").equals(u.state()));
        s.write("UPDATE economy_team_usage SET state=?,actual_micros=? WHERE " + ROOT + " AND execution_id=? AND state=?",
                terminal,actual,s.tenant,s.client,s.task.ownerJiacn(),s.task.taskId(),executionId,u.state());
        s.write("UPDATE economy_team_day SET pending_micros=pending_micros-?,spent_micros=spent_micros+? WHERE "
                + SCOPE + " AND utc_day=? AND pending_micros>=?",u.amount(),actual,s.tenant,s.client,u.day(),u.amount());
        if (actual>u.amount()) s.db.update("UPDATE economy_team_control SET tripped=1 WHERE " + SCOPE,s.tenant,s.client);
    }
}
