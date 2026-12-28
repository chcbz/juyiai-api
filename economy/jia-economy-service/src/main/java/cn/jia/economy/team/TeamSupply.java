package cn.jia.economy.team;

import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.service.EconomyScope;
import cn.jia.economy.task.TaskBillingException;
import cn.jia.economy.task.TeamBilling.Member;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.*;

import static cn.jia.economy.task.TaskBillingException.Reason.CHARGE_CONFLICT;
import static cn.jia.economy.team.TeamPrice.*;

/** Scope facts shared by provider publication and task billing. No synthetic task is needed. */
class TeamSupply {
    static final String SCOPE = "tenant_id=? AND client_id=?";
    final JdbcTemplate db;
    final String tenant, client;

    TeamSupply(JdbcTemplate db, EconomyPreviewGate gate, EconomyScope scope, boolean readOnly) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !(TransactionSynchronizationManager.getResource(Objects.requireNonNull(db.getDataSource())) instanceof ConnectionHolder holder)
                || (!readOnly && TransactionSynchronizationManager.isCurrentTransactionReadOnly()))
            throw new IllegalStateException("Team funds require the task datasource transaction");
        // A different manager can synchronize a second, still auto-committing datasource.
        try {
            if (holder.getConnection().getAutoCommit()) throw new IllegalStateException("Team datasource is not transactional");
        } catch (SQLException error) {
            throw new IllegalStateException("Cannot verify team datasource transaction",error);
        }
        this.db = db;
        this.tenant = scope.tenantId();
        this.client = scope.clientId();
        gate.requireMutationAllowed(tenant, client);
    }

    record Control(boolean signing, boolean dispatch, String fee, long callLimit, long taskLimit,
                   long finalFloor, long dailyLimit, boolean tripped) {
        void requireLimits() {
            require(callLimit > 0 && finalFloor > 0 && taskLimit >= finalFloor && dailyLimit >= finalFloor);
        }
    }

    Control control(boolean exclusive) {
        return control(exclusive ? "FOR UPDATE" : "FOR SHARE");
    }

    Control control(String lock) {
        return one("SELECT * FROM economy_team_control WHERE " + SCOPE + " AND synthetic_only=1 "
                + lock, (r,i) -> new Control(r.getInt("signing")==1,
                r.getInt("dispatching")==1, r.getString("fee_revision"), r.getLong("call_micros"),
                r.getLong("task_micros"), r.getLong("final_micros"), r.getLong("daily_micros"),
                r.getInt("tripped")!=0), tenant, client);
    }

    int tariff(Control control) {
        return tariff(control,"FOR SHARE");
    }

    int tariff(Control control, String lock) {
        require(control.signing() && control.dispatch() && !control.tripped());
        control.requireLimits();
        id(control.fee());
        int bps = one("SELECT fee_bps FROM economy_team_fee WHERE " + SCOPE + " AND fee_revision=? " + lock,
                (r,i) -> r.getInt(1), tenant, client, control.fee());
        require(bps>=0 && bps<10000);
        return bps;
    }

    private static final String EARNINGS = " FROM economy_team_eligibility e JOIN economy_account a"
            + " ON a.tenant_id=e.tenant_id AND a.client_id=e.client_id AND a.account_id=e.account_id"
            + " AND a.owner_type=e.owner_type AND a.owner_id=e.owner_id AND a.currency='WEN' AND a.purpose='EARNINGS'"
            + " AND a.status='ACTIVE' AND a.allow_negative=0 AND a.balance_wen>=0";
    private static final String SYNTHETIC_AGENT = " e.owner_type='AGENT' AND e.funds_class='SYNTHETIC_UNRESTRICTED'";

    void requireEarnings(Member member) {
        id(one("SELECT e.account_id" + EARNINGS + " WHERE" + SYNTHETIC_AGENT
                + " AND e.tenant_id=? AND e.client_id=? AND e.owner_id=? AND e.owner_jiacn=? AND e.binding_id=? FOR SHARE",
                (r,i)->r.getString(1),tenant,client,member.agentId(),member.ownerJiacn(),member.bindingId()));
    }

    private static final int BATCH = 128;
    Set<Member> available(String template, List<Member> members) {
        id(template);
        var requested = members.stream().filter(TeamPrice::validMember).distinct().toList();
        if (requested.isEmpty()) return Set.of();
        var policy = control("");
        tariff(policy,"");
        var result = new HashSet<Member>();
        for (int start=0; start<requested.size(); start+=BATCH) {
            var batch = requested.subList(start,Math.min(start+BATCH,requested.size()));
            var args = new ArrayList<Object>();
            Collections.addAll(args,tenant,client,template,policy.fee(),System.currentTimeMillis());
            for (var m : batch) Collections.addAll(args,m.slot(),m.agentId());
            // The head lookup intentionally has no eligibility, price, binding or validity filter.
            String sql = "SELECT o.slot_id,o.agent_id,o.owner_jiacn,o.binding_id,o.offer_id,e.account_id" + EARNINGS
                    + " JOIN economy_team_offer o ON o.tenant_id=e.tenant_id AND o.client_id=e.client_id"
                    + " AND o.agent_id=e.owner_id AND o.owner_jiacn=e.owner_jiacn AND o.binding_id=e.binding_id"
                    + " WHERE" + SYNTHETIC_AGENT + " AND o.tenant_id=? AND o.client_id=? AND o.template_id=?"
                    + " AND o.fee_revision=? AND o.valid_until_ms>? AND o.accepted=1 AND o.gross_wen>0 AND o.revision_no>0"
                    + " AND (o.slot_id,o.agent_id) IN (" + String.join(",",Collections.nCopies(batch.size(),"(?,?)")) + ")"
                    + " AND o.revision_no=(SELECT h.revision_no FROM economy_team_offer h"
                    + " WHERE h.tenant_id=o.tenant_id AND h.client_id=o.client_id AND h.template_id=o.template_id"
                    + " AND h.slot_id=o.slot_id AND h.agent_id=o.agent_id ORDER BY h.revision_no DESC LIMIT 1)";
            db.query(sql, r->{
                var m = new Member(r.getString(1),r.getString(2),r.getString(3),r.getLong(4));
                if (batch.contains(m) && validId(r.getString(5)) && validId(r.getString(6))) result.add(m);
            },args.toArray());
        }
        return Set.copyOf(result);
    }

    void write(String sql, Object... args) { conflict(db.update(sql,args)==1); }
    <T> T one(String sql, RowMapper<T> reader, Object... args) {
        var rows = db.query(sql,reader,args);
        conflict(rows.size()==1);
        return rows.getFirst();
    }
    static void conflict(boolean valid) { if (!valid) throw new TaskBillingException(CHARGE_CONFLICT); }
}
