package cn.jia.economy.team;

import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.task.TaskBillingException;
import cn.jia.economy.task.TaskBillingService.Task;
import cn.jia.economy.task.TeamBilling.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Objects;

import static cn.jia.economy.task.TaskBillingException.Reason.CHARGE_CONFLICT;
import static cn.jia.economy.team.TeamPrice.*;

/** Scoped JDBC adapter, instantiated only after the caller locked its task root. Current reads
 * matter even with InnoDB REPEATABLE READ: the caller may already have established a snapshot. */
final class TeamStore {
    static final String SCOPE = "tenant_id=? AND client_id=?";
    static final String ROOT = SCOPE + " AND owner_jiacn=? AND task_id=?";
    final JdbcTemplate db;
    final Task task;
    final String tenant, client;

    TeamStore(JdbcTemplate db, EconomyPreviewGate gate, Task task) {
        this(db,gate,task,false);
    }

    TeamStore(JdbcTemplate db, EconomyPreviewGate gate, Task task, boolean readOnly) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource()))
                || (!readOnly && TransactionSynchronizationManager.isCurrentTransactionReadOnly()))
            throw new IllegalStateException("Team funds require the task datasource transaction");
        this.db = db;
        this.task = task;
        this.tenant = task.scope().tenantId();
        this.client = task.scope().clientId();
        gate.requireMutationAllowed(tenant, client);
        id(task.ownerJiacn());
        id(task.taskId());
    }

    record Control(boolean signing, boolean dispatch, String fee, long callLimit, long taskLimit,
                   long finalFloor, long dailyLimit, boolean tripped) {
        void requireLimits() {
            require(callLimit > 0 && finalFloor > 0 && taskLimit >= finalFloor && dailyLimit >= finalFloor);
        }
    }

    Control control(boolean budgetLock) {
        return control(budgetLock ? "FOR UPDATE" : "FOR SHARE");
    }

    Control control(String lock) {
        return one("SELECT * FROM economy_team_control WHERE " + SCOPE + " AND synthetic_only=1 "
                + lock, (r,i) -> new Control(r.getInt("signing")==1,
                r.getInt("dispatching")==1, r.getString("fee_revision"), r.getLong("call_micros"),
                r.getLong("task_micros"), r.getLong("final_micros"), r.getLong("daily_micros"),
                r.getInt("tripped")!=0), tenant, client);
    }

    int tariff(Control control) {
        require(control.signing() && control.dispatch() && !control.tripped());
        control.requireLimits();
        id(control.fee());
        return one("SELECT fee_bps FROM economy_team_fee WHERE " + SCOPE + " AND fee_revision=? FOR SHARE",
                (r,i) -> r.getInt(1), tenant, client, control.fee());
    }

    record Offer(Line line, long until) {}
    Offer offer(String template, Member member, String fee, int bps, String frozenOffer) {
        String sql = "SELECT * FROM economy_team_offer WHERE " + SCOPE
                + " AND template_id=? AND slot_id=? AND agent_id=?";
        RowMapper<Offer> mapper = (r,i) -> {
            require(r.getInt("accepted")==1 && r.getLong("revision_no")>0
                    && member.ownerJiacn().equals(r.getString("owner_jiacn"))
                    && member.bindingId()==r.getLong("binding_id") && fee.equals(r.getString("fee_revision")));
            return new Offer(line(member,r.getString("offer_id"),r.getLong("gross_wen"),bps),r.getLong("valid_until_ms"));
        };
        // New prices supersede discovery only; the accepted publication remains valid until its own expiry.
        return frozenOffer == null
                ? one(sql + " ORDER BY revision_no DESC LIMIT 1 FOR SHARE", mapper, tenant,client,template,member.slot(),member.agentId())
                : one(sql + " AND offer_id=? FOR SHARE", mapper, tenant,client,template,member.slot(),member.agentId(),frozenOffer);
    }

    String eligible(String type, String owner, String jiacn, long binding) {
        return one("SELECT account_id FROM economy_team_eligibility WHERE " + SCOPE
                + " AND owner_type=? AND owner_id=? AND owner_jiacn=? AND binding_id=?"
                + " AND funds_class='SYNTHETIC_UNRESTRICTED' FOR SHARE", (r,i)->r.getString(1),
                tenant,client,type,owner,jiacn,binding);
    }

    record Charge(String original, String payer, long gross, String reserve, String state, String terminal, long version) {}
    Charge lockCharge() {
        Charge c = one("SELECT * FROM economy_task_charge WHERE " + ROOT + " FOR UPDATE",
                (r,i)->new Charge(r.getString("quote_id"),r.getString("payer_user_id"),r.getLong("amount_wen"),
                        r.getString("reserve_transaction_id"),r.getString("state"),r.getString("terminal_transaction_id"),
                        r.getLong("escrow_version")),tenant,client,task.ownerJiacn(),task.taskId());
        conflict(c.original()!=null && c.original().startsWith("tq_team_") && c.gross()>0);
        return c;
    }

    record Allocation(long revision, String reserve, String quote, String digest, String previous) {}
    Allocation allocation(Charge charge) {
        Allocation a = one("SELECT * FROM economy_team_allocation WHERE " + ROOT
                + " ORDER BY revision_no DESC LIMIT 1 FOR UPDATE", (r,i)->new Allocation(r.getLong("revision_no"),
                r.getString("reserve_id"),r.getString("quote_id"),r.getString("allocation_digest"),r.getString("previous_digest")),
                tenant,client,task.ownerJiacn(),task.taskId());
        conflict(a.reserve().equals(charge.reserve()) && a.revision()>0
                && (a.revision()!=1 || a.quote().equals(charge.original())));
        return a;
    }

    void append(String reserve, long revision, String previous, TeamSnapshot snap) {
        var q = snap.quote();
        write("INSERT INTO economy_team_allocation(tenant_id,client_id,owner_jiacn,task_id,revision_no,reserve_id,"
                + "quote_id,allocation_digest,previous_digest) VALUES(?,?,?,?,?,?,?,?,?)",tenant,client,task.ownerJiacn(),
                task.taskId(),revision,reserve,q.quoteId(),q.allocationDigest(),previous);
        for (var l : q.lines()) {
            var m = l.member();
            write("INSERT INTO economy_team_line(tenant_id,client_id,reserve_id,revision_no,slot_id,offer_id,agent_id,"
                    + "owner_jiacn,binding_id,account_id,gross_wen,fee_wen,net_wen) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    tenant,client,reserve,revision,m.slot(),l.offerId(),m.agentId(),m.ownerJiacn(),m.bindingId(),
                    snap.accounts().get(m.slot()),l.grossWen(),l.feeWen(),l.netWen());
        }
    }

    void verifyLines(Allocation a, TeamSnapshot snap) {
        List<Line> lines = db.query("SELECT * FROM economy_team_line WHERE " + SCOPE
                + " AND reserve_id=? AND revision_no=? ORDER BY slot_id FOR SHARE",(r,i)->{
            var m = new Member(r.getString("slot_id"),r.getString("agent_id"),r.getString("owner_jiacn"),r.getLong("binding_id"));
            conflict(r.getString("account_id").equals(snap.accounts().get(m.slot())));
            return new Line(m,r.getString("offer_id"),r.getLong("gross_wen"),r.getLong("fee_wen"),r.getLong("net_wen"));
        },tenant,client,a.reserve(),a.revision());
        conflict(lines.equals(snap.quote().lines()) && a.digest().equals(snap.quote().allocationDigest()));
    }

    void write(String sql, Object... args) { conflict(db.update(sql,args)==1); }
    <T> T one(String sql, RowMapper<T> reader, Object... args) {
        var rows = db.query(sql,reader,args);
        conflict(rows.size()==1);
        return rows.getFirst();
    }
    static void conflict(boolean valid) { if (!valid) throw new TaskBillingException(CHARGE_CONFLICT); }
}
