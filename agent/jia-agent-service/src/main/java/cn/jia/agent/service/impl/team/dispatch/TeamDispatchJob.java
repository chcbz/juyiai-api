package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.team.*;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.CronSchedule;
import cn.jia.task.scheduling.CronScheduleService;
import cn.jia.task.scheduling.ScheduledInvocation;
import cn.jia.task.scheduling.ScheduledJobHandler;
import cn.jia.task.scheduling.SchedulingReadiness;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;

/** Durable task registration, not a second process timer. Only explicitly configured partitions. */
@Component
@Profile("!prod & !production")
@ConditionalOnProperty(name="cyf.task.scheduling.enabled",havingValue="true")
public final class TeamDispatchJob implements ScheduledJobHandler,ApplicationListener<ApplicationReadyEvent> {
    private static final Logger LOG=LoggerFactory.getLogger(TeamDispatchJob.class);
    private static final String NAME="agent.team-dispatch";
    private static final int PAGE=32;
    private final CronScheduleService cron;
    private final FixedTenantAdmissionPolicy partition;
    private final TeamWakeups wakeups;
    private final DispatchStore rows;
    private final TeamDispatchPump pump;
    private final Environment env;
    private final ObjectProvider<SchedulingReadiness> readiness;
    private volatile Set<String> registered=Set.of();

    public TeamDispatchJob(CronScheduleService cron,FixedTenantAdmissionPolicy partition,TeamWakeups wakeups,
                           DispatchStore rows,TeamDispatchPump pump,Environment env,ObjectProvider<SchedulingReadiness> readiness) {
        this.cron=cron; this.partition=partition; this.wakeups=wakeups;
        this.rows=rows; this.pump=pump; this.env=env; this.readiness=readiness;
    }
    @Override public String getName() { return NAME; }
    @Override public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!"true".equals(env.getProperty("cyf.team.recovery-enabled")) && !"true".equals(env.getProperty("cyf.team.dispatch-enabled"))) return;
        String expression=env.getProperty("cyf.team.recovery-cron","0/2 * * * * *");
        // RECRUIT needs the previous settled pass to be fresh (<30s). Never allow calendar gaps.
        if (!expression.matches("(?:[*]|[0*]/[1-5])(?: [*]){5}"))
            throw new IllegalArgumentException("cyf.team.recovery-cron requires *, 0/N or */N seconds (N=1..5) and five wildcards");
        String clients=env.getProperty("cyf.team.clients",Objects.toString(partition.clientId(),""));
        if (clients.isEmpty()) return;
        var configured=Set.of(clients.split(",",-1));
        for (String client:configured) {
            if (!TeamPlan.id(client) || client.length()>50) throw new IllegalArgumentException("Invalid team partition");
            partition.requireAdmitted(partition.businessTenantId(),client);
        }
        for (String client:configured) cron.register(new CronSchedule(client,NAME,"",expression,"UTC",CronSchedule.Misfire.COALESCE));
        registered=configured;
    }
    boolean registered(TeamScope s) {
        return partition.businessTenantId().equals(s.tenantId()) && registered.contains(s.clientId());
    }
    // Only new orders need this gate. Recovery must run even on the very first consumer pass.
    boolean ready(TeamScope s) {
        return registered(s) && consumerReady(s.clientId());
    }
    private boolean consumerReady(String client) {
        var consumers=readiness.stream().limit(2).toList();
        return consumers.size()==1 && consumers.getFirst().ready(client,NAME);
    }
    @Override public void executeScheduled(ScheduledInvocation invocation) {
        String tenant=invocation.tenantId(); var key=invocation.key(); String client=key.clientId();
        partition.requireAdmitted(tenant,client);
        if (!registered.contains(client) || !NAME.equals(key.handler()) || !key.targetNode().isEmpty()
                || !key.businessKey().startsWith("cron:") || TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalArgumentException("Invalid team discovery context");
        for (var kind:TeamWakeups.Kind.values()) {
            // Only a settled occurrence proves consumption in this ownership round. Leave mandates
            // due until then; the next ready pass checks expiry before signing. INIT is independent.
            if (kind==TeamWakeups.Kind.RECRUIT && !consumerReady(client)) continue;
            for (var hint:wakeups.due(tenant,client,kind,PAGE)) {
                if (same(tenant,client,hint.scope()) && hint.kind()==kind) attempt(kind.name(),()->wakeups.process(hint));
            }
        }
        for (String phase:TeamDispatchPump.PHASES) {
            for (var due:rows.attempts(tenant,client,phase,System.currentTimeMillis(),PAGE)) {
                if (same(tenant,client,due.scope()) && !attempt(phase,()->pump.reconcile(due)))
                    attempt("DEFER",()->pump.defer(due));
            }
        }
        // Rotate across S before allocating a second slot to any one task.
        var batches=new LinkedHashMap<DispatchStore.Wake,Deque<String>>();
        var claimedOrBusy=new HashSet<DispatchStore.Wake>();
        for (var hint:rows.runs(tenant,client,System.currentTimeMillis(),PAGE)) {
            if (!same(tenant,client,hint.scope())) continue;
            if (!attempt("RUN",()->{
                var batch=pump.prepare(hint);
                for (var withdrawal:batch.withdrawals()) attempt("WITHDRAW",()->pump.reconcile(withdrawal));
                if (batch.swap()) attempt("SWAP",()->pump.swap(hint));
                if (!batch.nodes().isEmpty()) batches.put(hint,new ArrayDeque<>(batch.nodes()));
            })) attempt("DEFER",()->pump.defer(hint));
        }
        while (!batches.isEmpty()) {
            var it=batches.entrySet().iterator();
            while (it.hasNext()) {
                var entry=it.next(); var hint=entry.getKey(); var queue=entry.getValue();
                String node=queue.removeFirst();
                attempt("CLAIM",()->{
                    // An occupied Agent is still eligible. Keep the scheduled wake from prepare().
                    if (pump.claim(hint,node)!=TeamDispatchPump.ClaimResult.SKIPPED) claimedOrBusy.add(hint);
                });
                if (queue.isEmpty()) {
                    it.remove();
                    if (!claimedOrBusy.contains(hint)) attempt("WAIT",()->pump.waiting(hint));
                }
            }
        }
    }
    private static boolean same(String tenant,String client,TeamScope s) {
        return tenant.equals(s.tenantId()) && client.equals(s.clientId());
    }
    private static boolean attempt(String stage,Runnable action) {
        try { action.run(); return true; }
        catch (RuntimeException failure) {
            // The durable fact remains pending. Exceptions from SQL/adapters may contain private data.
            LOG.warn("Team recovery deferred at {} ({})",stage,failure.getClass().getSimpleName());
            return false;
        }
    }
}
