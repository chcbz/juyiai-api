package cn.jia.agent.hosting;

import cn.jia.agent.mapper.hosting.HostingOutboundStore.Grant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Process-local hints only. SQL is authoritative even after a wakeup. */
public final class HostingExchangeWakeups {
    private record Key(String tenant, String client, String host, String authorization) {
        Key(Grant grant) { this(grant.tenantId(), grant.clientId(), grant.hostId(), grant.authorizationId()); }
    }
    private final Map<Key, Runnable> waiting = new HashMap<>();
    private long generation;

    public synchronized long snapshot() { return generation; }

    // Called only after a successful, authenticated empty exchange. A commit
    // during the query must force a recheck rather than lose the wakeup.
    public synchronized Runnable subscribe(long before, Grant grant, Runnable wake) {
        var key = new Key(grant);
        if (before != generation) {
            wake.run(); // Query raced a commit; immediately recheck, without storing a waiter.
            return () -> {};
        }
        if (waiting.putIfAbsent(key, wake) != null) return null;
        return () -> { synchronized (this) { waiting.remove(key, wake); } };
    }

    void afterCommit(Grant grant) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                Runnable wake;
                synchronized (HostingExchangeWakeups.this) {
                    generation++;
                    wake = waiting.remove(new Key(grant));
                }
                if (wake != null) {
                    try { wake.run(); }
                    catch (RuntimeException disconnected) {
                        // A closed HTTP connection cannot undo a committed command.
                        // The next authenticated exchange reads the same queue.
                    }
                }
            }
        });
    }
}
