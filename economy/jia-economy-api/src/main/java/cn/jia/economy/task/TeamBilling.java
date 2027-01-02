package cn.jia.economy.task;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Internal team-only boundary. Under the owning task lock and the caller's transaction.
 * Actors, capabilities and price sources are authoritative server facts, never client DTOs.
 * Never fall through to single-agent billing on a missing implementation or receipt. */
public interface TeamBilling {
    record Member(String slot, String agentId, String ownerJiacn, long bindingId) { }
    record Line(Member member, String offerId, long grossWen, long feeWen, long netWen) { }
    record Quote(String quoteId, String planDigest, String feeRevision, int feeBps,
                 long expiresAtMs, List<Line> lines, long totalWen, long totalFeeWen,
                 String allocationDigest) {
        public Quote { lines = List.copyOf(lines); }
    }
    enum State { HELD, CAPTURED, RELEASED }
    record Receipt(String reserveTransactionId, long allocationRevision, String allocationDigest,
                   long totalWen, State state, String terminalTransactionId) { }
    /** Discovery only. A quote and a new signature must independently check supply. */
    default Set<Member> availableOffers(TaskBillingService.Task task, String template, List<Member> members) {
        return Set.of();
    }
    /** Recheck an initial preview against its frozen terms. Never creates a quote or a hold. */
    default boolean previewAvailable(TaskBillingService.Task task, String payerUserId, String quoteId, String planDigest) {
        return false;
    }
    /** Delegated first quote only, after locking all candidate identities in the signing transaction. */
    default Set<Member> selectableOffers(TaskBillingService.Task task, String template, List<Member> members) {
        return Set.of();
    }
    record Proposal(String planDigest, List<Member> members) {
        public Proposal { members = List.copyOf(members); }
    }
    /** One complete quality band, in preference order. Publish only the cheapest affordable plan.
     * Empty means all prices exceed the ceiling; any invalid offer fails the whole comparison. */
    Optional<Quote> quoteBest(TaskBillingService.Task task, String payerUserId, String template,
                              List<Proposal> proposals, long expiresAtMs, long ceilingWen);
    /** Quote by published offer; maximum validity is set by Agent, provider may shorten. */
    Quote quote(TaskBillingService.Task task, String payerUserId, String template, String planDigest,
                List<Member> members, long expiresAtMs);
    /** Inherit unchanged signed lines. A changed price is preview-only, never an additional hold. */
    default Quote quoteReplacement(TaskBillingService.Task task, String payerUserId, String template, String planDigest,
                                   List<Member> members, long expiresAtMs, long allocationRevision, String allocationDigest) {
        throw new TaskBillingException(TaskBillingException.Reason.RESERVATION_REQUIRED);
    }
    Receipt hold(TaskBillingService.Task task, String payerUserId, String quoteId, String planDigest);
    Receipt reassign(TaskBillingService.Task task, String payerUserId, long allocationRevision,
                     String allocationDigest, String newQuoteId, String newPlanDigest);
    Receipt captureSplit(TaskBillingService.Task task, long allocationRevision, String allocationDigest,
                         String deliveryId, long deliveryVersion, String batchSha256);
    Receipt release(TaskBillingService.Task task);

    /** Separate metering budget, not a second user charge. Execution id is unique; no retry on UNKNOWN. */
    interface Usage {
        enum Headroom { AVAILABLE, UNAVAILABLE, EXCEEDED }
        /** Advisory only. A closed gate or absent hold is not proof of excess usage. */
        default Headroom headroom(TaskBillingService.Task task, boolean finalNode, long maxCostMicros) {
            return Headroom.UNAVAILABLE;
        }
        default boolean available(TaskBillingService.Task task, boolean finalNode, long maxCostMicros) {
            return headroom(task,finalNode,maxCostMicros)==Headroom.AVAILABLE;
        }
        /** First reservation freezes the server's metering policy for this execution. */
        void reserve(TaskBillingService.Task task, String executionId, boolean finalNode, long maxCostMicros);
        /** Only the first successful consumer can cross the gateway. */
        boolean consume(TaskBillingService.Task task, String executionId);
        /** Result staged in the caller's transaction. Only a zero-cost simulation settles here. */
        void staged(TaskBillingService.Task task, String executionId);
        /** Zero only: void an unconsumed reservation or settle a legacy zero-cost simulation. */
        void reconcile(TaskBillingService.Task task, String executionId, long actualCostMicros, boolean provenNotStarted);
    }
}
