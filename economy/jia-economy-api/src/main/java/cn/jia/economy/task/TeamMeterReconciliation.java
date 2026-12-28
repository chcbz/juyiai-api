package cn.jia.economy.task;

import cn.jia.economy.task.TaskBillingService.Task;

/** Internal isolated meter only, never an HTTP or runtime-report boundary. The trusted caller
 * authenticates the meter and verifies the original task, execution, call and amount against its
 * final receipt before entering the task-root-locked write transaction. A digest is not authority.
 * Unknown cost stays pending: do not call with a placeholder, a timeout or a failure report.
 *
 * <p>Requires db/economy-team-v2.sql, a non-production profile, economy.team.isolated-enabled=true,
 * economy.preview.enabled=true with this exact allowed scope, and synthetic_only=1. Only reservations
 * frozen as receipt-required qualify. Use after consumption, before or after result staging or release. */
public interface TeamMeterReconciliation {
    enum Result { APPLIED, REPLAYED }

    /** One globally unique meter call ID (at most 100 characters) and one lowercase SHA-256 of
     * the original receipt. Only exact replays succeed. Positive platform micros, never WEN. */
    Result reconcile(Task task, String executionId, String meterCallId, String receiptSha256, long actualCostMicros);
}
