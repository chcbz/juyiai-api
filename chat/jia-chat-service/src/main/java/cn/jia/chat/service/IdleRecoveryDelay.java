package cn.jia.chat.service;

/** Owned by one relay under its lifecycle lock. Only successful, fully idle passes advance it. */
final class IdleRecoveryDelay {
    private static final long FIRST = 15_000L;
    private static final long MAX = 60_000L;
    private long next = FIRST;

    void reset() { next = FIRST; }

    long afterScan(boolean idle, long activeDelay) {
        if (!idle) {
            reset();
            return activeDelay;
        }
        long delay = next;
        next = Math.min(MAX, next * 2);
        return delay;
    }
}
