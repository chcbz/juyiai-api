package cn.jia.economy.task;

import cn.jia.economy.service.EconomyScope;

/** Internal synthetic supply only. Caller locks identity, authority and approved prices,
 * and owns the idempotency receipt in the same transaction. */
public interface TeamOfferPublication {
    record Published(String offerId, long revision) {}

    /** Zero expects a new stream. Withdrawal copies the current publication's terms. */
    Published append(EconomyScope scope, String template, TeamBilling.Member member, long expectedRevision,
                     String feeRevision, long grossWen, long validUntilMs, boolean accepted);
}
