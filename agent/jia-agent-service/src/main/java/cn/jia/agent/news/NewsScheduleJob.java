package cn.jia.agent.news;

import cn.jia.agent.mapper.NewsScheduleMapper;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.ScheduleService;
import cn.jia.task.scheduling.ScheduledInvocation;
import cn.jia.task.scheduling.ScheduledJobHandler;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name="cyf.task.scheduling.enabled", havingValue="true")
public final class NewsScheduleJob implements ScheduledJobHandler {
    private final NewsScheduleMapper rows;
    private final ScheduleService scheduler;
    private final FixedTenantAdmissionPolicy scope;
    private final TransactionTemplate transaction;
    private final NewsGateway gateway;

    public NewsScheduleJob(NewsScheduleMapper rows, ScheduleService scheduler, FixedTenantAdmissionPolicy scope,
                           PlatformTransactionManager manager, NewsGateway gateway) {
        this.rows=rows; this.scheduler=scheduler; this.scope=scope; this.gateway=gateway;
        transaction=new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    }
    @Override public String getName() { return NewsSchedules.HANDLER; }

    @Override public void executeScheduled(ScheduledInvocation invocation) {
        var key=invocation.key(); String id=key.businessKey();
        scope.requireAdmitted(invocation.tenantId(),key.clientId());
        // Commit the occurrence and next deadline before any external IO. A stale lease cannot replay it.
        var delivery=transaction.execute(status -> {
            long now=System.currentTimeMillis();
            var d=rows.due(invocation.tenantId(),key.clientId(),id,now);
            if(d==null) return null;
            var s=new OwnerScope(invocation.tenantId(),key.clientId(),d.owner());
            long end=NewsSchedules.endExclusive(d.endDate());
            long next=NewsSchedules.next(d.period(),now);
            boolean bound=rows.linchong(s.tenantId(),s.clientId(),s.ownerJiacn(),d.agent())!=null;
            String outcome=now>=end?"EXPIRED":bound?"PENDING":"UNBOUND";
            Long future=bound && next<end ? next : null;
            String state=now>=end?"ENDED":!bound?"PAUSED":future==null?"ENDED":"ACTIVE";
            if(rows.advance(s,id,d.nextAt(),future,state,outcome)!=1) throw new IllegalStateException("Occurrence changed");
            if(future!=null) scheduler.reschedule(key,future);
            return outcome.equals("PENDING")?d:null;
        });
        if(delivery==null) return;
        var owner=new OwnerScope(invocation.tenantId(),key.clientId(),delivery.owner());
        rows.finish(owner,id,delivery.nextAt(),gateway.deliver(owner,id,delivery));
    }
}
