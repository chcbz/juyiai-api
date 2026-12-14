package cn.jia.task.scheduling;

import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.dao.TaskItemDao;
import cn.jia.task.entity.TaskItemEntity;
import cn.jia.task.entity.TaskPlanEntity;
import cn.jia.task.mapper.ScheduledWorkMapper;
import cn.jia.task.mapper.TaskPlanCursorMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Materializes facts, never sends a notification or initiates a payment. Existing plans without a
 * cursor remain readable as-is. No scan of historical plans at application startup. */
@Component
@ConditionalOnProperty(name="cyf.task.scheduling.enabled",havingValue="true")
public final class TaskPlanProjection implements ScheduledJobHandler {
    static final String HANDLER = "task.plan-project";
    private static final long LOOKAHEAD = 10 * 60_000L;
    private static final int BATCH = 128;
    private final TaskPlanCursorMapper rows;
    private final TaskItemDao items;
    private final ScheduledWorkMapper clock;
    private final ScheduleService scheduler;
    private final FixedTenantAdmissionPolicy scope;
    private final TransactionTemplate tx;

    public TaskPlanProjection(TaskPlanCursorMapper rows, TaskItemDao items, ScheduledWorkMapper clock,
                              ScheduleService scheduler, FixedTenantAdmissionPolicy scope, PlatformTransactionManager manager) {
        this.rows=rows; this.items=items; this.clock=clock; this.scheduler=scheduler; this.scope=scope;
        this.tx=new TransactionTemplate(manager);
    }
    @Override public String getName() { return HANDLER; }
    private ScheduleKey key(TaskPlanEntity p) {
        return new ScheduleKey(p.getClientId(),HANDLER,p.getId().toString(),"");
    }
    private static void changed(int count) {
        if (count!=1) throw new IllegalStateException("Plan projection changed");
    }
    public TaskPlanEntity lock(long id) {
        var plan=rows.parent(scope.businessTenantId(),id);
        if (plan==null || !scope.businessTenantId().equals(plan.getTenantId()))
            throw new IllegalArgumentException("Plan unavailable");
        if (scope.clientId()!=null) scope.requireAdmitted(plan.getTenantId(),plan.getClientId());
        return plan;
    }
    /** Caller holds the parent row in its transaction. Only replace future points on an explicit edit. */
    public long now() { return clock.nowMillis(); }
    public void register(TaskPlanEntity plan,long now) {
        if (Integer.valueOf(0).equals(plan.getStatus())) return;
        scope.requireAdmitted(plan.getTenantId(),plan.getClientId());
        var rule=TaskPlanRules.compile(plan);
        Long first=TaskPlanRules.firstAtOrAfter(rule,plan,now);
        if (first==null) throw new IllegalArgumentException("No remaining plan occurrence");
        changed(rows.insert(plan,first));
        project(plan,first,now+LOOKAHEAD,BATCH);
    }
    public void stop(TaskPlanEntity plan) {
        if (plan.getClientId()==null) return; // Historical unbound rows have no cursor.
        Long due=rows.lock(plan);
        if (due!=null) {
            changed(rows.remove(plan,due));
            scheduler.cancel(key(plan));
        }
    }
    @Override public void executeScheduled(ScheduledInvocation invocation) {
        ScheduleAdmission.requireInvocation(scope,invocation);
        var key=invocation.key();
        if (!HANDLER.equals(key.handler())) throw new IllegalArgumentException("Wrong plan key");
        tx.executeWithoutResult(status -> {
            var plan=rows.parent(invocation.tenantId(),Long.parseLong(key.businessKey()));
            if (plan==null || !key.equals(key(plan)) || !invocation.tenantId().equals(plan.getTenantId())) return;
            Long due=rows.lock(plan);
            if (due==null) return;
            if (!Integer.valueOf(1).equals(plan.getStatus())) { stop(plan); return; }
            long until=now()+LOOKAHEAD;
            if (due<=until) project(plan,due,until,BATCH);
        });
    }
    /** Only the authenticated calendar owner can extend a projection. Never commit a partial page. */
    public void calendar(String client,String owner,long end) {
        String tenant=scope.tenantForClient(client);
        if (owner==null || owner.isBlank()) throw new IllegalArgumentException("Missing owner");
        tx.executeWithoutResult(status -> {
            int remaining=4096;
            for (long id: rows.window(tenant,client,owner,end)) {
                var p=rows.parent(tenant,id);
                if (p==null || !tenant.equals(p.getTenantId()) || !client.equals(p.getClientId()) ||
                        !owner.equals(p.getJiacn()) || !Integer.valueOf(1).equals(p.getStatus())) continue;
                Long due=rows.lock(p);
                if (due==null || due>=end) continue;
                remaining-=project(p,due,end-1,remaining);
                Long next=rows.lock(p);
                if (next!=null && next<end) throw new IllegalArgumentException("Calendar projection too large");
            }
        });
    }
    private int project(TaskPlanEntity p,long due,long until,int budget) {
        var calculator=TaskPlanRules.compile(p).calculator();
        Long next=due;
        int written=0;
        while (next!=null && next<=until && written<budget) {
            var item=new TaskItemEntity();
            item.setPlanId(p.getId()); item.setStatus(1); item.setExecuteTime(next);
            item.setClientId(p.getClientId()); item.setTenantId(p.getTenantId());
            changed(items.insert(item));
            written++;
            next=calculator.next(next,0);
        }
        if (next==null) {
            changed(rows.remove(p,due));
            scheduler.cancel(key(p));
        } else {
            if (next!=due) changed(rows.advance(p,due,next));
            // Outages catch up in bounded transactions without discarding financial occurrences.
            scheduler.reschedule(key(p),next-LOOKAHEAD);
        }
        return written;
    }
}
