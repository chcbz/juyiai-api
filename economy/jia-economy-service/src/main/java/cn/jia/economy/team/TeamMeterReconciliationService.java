package cn.jia.economy.team;

import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.task.TaskBillingException;
import cn.jia.economy.task.TaskBillingService.Task;
import cn.jia.economy.task.TeamMeterReconciliation;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static cn.jia.economy.team.TeamStore.*;

/** Only platform usage changes. Cancellation, replacement and stop-new do not invalidate old costs. */
@Service
@Profile("!prod & !production")
@ConditionalOnProperty(name="economy.team.isolated-enabled",havingValue="true")
@Transactional(propagation=Propagation.MANDATORY,rollbackFor=Exception.class)
public class TeamMeterReconciliationService implements TeamMeterReconciliation {
    private final JdbcTemplate db;
    private final EconomyPreviewGate gate;

    public TeamMeterReconciliationService(JdbcTemplate db, EconomyPreviewGate gate) {
        this.db=db;
        this.gate=gate;
    }

    @Override public Result reconcile(Task task,String executionId,String meterCallId,String receiptSha256,long actualCostMicros) {
        var s = new TeamStore(db,gate,task);
        conflict(TeamPrice.validId(meterCallId) && receiptSha256!=null && receiptSha256.matches("[0-9a-f]{64}")
                && actualCostMicros>0);
        s.control(true);
        var u = TeamUsageService.usage(s,executionId);
        conflict(u!=null && u.receiptRequired());
        if ("SETTLED".equals(u.state())) {
            // Never promote a legacy synthetic settlement into a trusted receipt, even at equal cost.
            conflict(Long.valueOf(actualCostMicros).equals(u.actual()));
            s.one("SELECT 1 FROM economy_team_meter_receipt WHERE " + ROOT
                    + " AND execution_id=? AND meter_call_id=? AND receipt_sha256=? AND actual_micros=? FOR UPDATE",
                    (r,i)->r.getInt(1),s.tenant,s.client,task.ownerJiacn(),task.taskId(),executionId,
                    meterCallId,receiptSha256,actualCostMicros);
            return Result.REPLAYED;
        }
        conflict("STARTED".equals(u.state()) && u.actual()==null);
        try {
            s.write("INSERT INTO economy_team_meter_receipt(tenant_id,client_id,owner_jiacn,task_id,execution_id,"
                    + "meter_call_id,receipt_sha256,actual_micros) VALUES(?,?,?,?,?,?,?,?)",s.tenant,s.client,
                    task.ownerJiacn(),task.taskId(),executionId,meterCallId,receiptSha256,actualCostMicros);
        } catch (DuplicateKeyException reused) {
            // The scope lock alone cannot serialize a reused call/evidence across tenants.
            throw new TaskBillingException(TaskBillingException.Reason.CHARGE_CONFLICT);
        }
        TeamUsageService.reconcileLocked(s,executionId,u,actualCostMicros,false);
        return Result.APPLIED;
    }
}
