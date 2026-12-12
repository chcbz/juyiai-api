package cn.jia.agent.schedules;

import cn.jia.agent.mapper.ToolScheduleMapper;
import cn.jia.agent.mapper.ToolScheduleMapper.Dispatch;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.ScheduleKey;
import cn.jia.task.scheduling.ScheduleService;
import cn.jia.task.scheduling.ScheduledInvocation;
import cn.jia.task.scheduling.ScheduledJobHandler;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.IOException;
import java.util.Set;

@Component
@ConditionalOnProperty(name="cyf.task.scheduling.enabled", havingValue="true")
public final class ToolScheduleJob implements ScheduledJobHandler {
    private static final Set<String> FAILED=Set.of("FAILED","CANCELLED","ABANDONED","REVOKED");
    private final ToolScheduleMapper rows;
    private final ScheduleService scheduler;
    private final FixedTenantAdmissionPolicy scope;
    private final TransactionTemplate transaction;
    private final ScheduleDelivery gateway;
    private final ScheduledOrders matters;

    public ToolScheduleJob(ToolScheduleMapper rows, ScheduleService scheduler, FixedTenantAdmissionPolicy scope,
                           PlatformTransactionManager manager, ScheduleDelivery gateway,ScheduledOrders matters) {
        this.rows=rows; this.scheduler=scheduler; this.scope=scope; this.gateway=gateway; this.matters=matters;
        transaction=new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    }
    @Override public String getName() { return ToolSchedules.HANDLER; }

    @Override public void executeScheduled(ScheduledInvocation invocation) {
        var key=invocation.key(); String id=key.businessKey();
        scope.requireAdmitted(invocation.tenantId(),key.clientId());
        if(id.startsWith("result:")) {
            var parts=id.split(":");
            poll(invocation,parts[1],Long.parseLong(parts[2]));
            return;
        }
        try {
            transaction.executeWithoutResult(status -> start(invocation,id));
        } catch (OrderRejected rejection) {
            // A rejected assignment rolls back the whole task. Pause only the exact failed version.
            transaction.executeWithoutResult(status -> {
                var d=rows.due(invocation.tenantId(),key.clientId(),id,System.currentTimeMillis());
                if(rejection.attempt.equals(d)) {
                    var s=new OwnerScope(invocation.tenantId(),key.clientId(),d.owner());
                    advance(s,id,d,null,"PAUSED","UNAVAILABLE",null);
                }
            });
        }
    }

    private static final class OrderRejected extends RuntimeException {
        final Dispatch attempt;
        OrderRejected(Dispatch attempt,RuntimeException cause) { super(cause); this.attempt=attempt; }
    }

    private void advance(OwnerScope s,String id,Dispatch d,Long next,String state,String outcome,String task) {
        if(rows.advance(s,id,d.nextAt(),next,state,outcome,task)!=1) throw new IllegalStateException("Occurrence changed");
    }

    private void start(ScheduledInvocation invocation,String id) {
        long now=System.currentTimeMillis();
        var key=invocation.key();
        var d=rows.due(invocation.tenantId(),key.clientId(),id,now);
        if(d==null) return;
        var s=new OwnerScope(invocation.tenantId(),key.clientId(),d.owner());
        long end=ToolSchedules.endExclusive(d.endDate());
        if(now>=end) { advance(s,id,d,null,"ENDED","EXPIRED",null); return; }
        if(!d.persona().equals(rows.persona(s.tenantId(),s.clientId(),s.ownerJiacn(),d.agent()))) {
            advance(s,id,d,null,"PAUSED","UNBOUND",null); return;
        }
        String task;
        try { task=matters.place(s,id,d); }
        catch(PositionSkillException failure) {
            if(failure.status()>=500) throw failure;
            throw new OrderRejected(d,failure);
        }
        long next=ToolSchedules.next(d.period(),now);
        advance(s,id,d,next<end?next:null,next<end?"ACTIVE":"ENDED","PENDING",task);
        if(next<end) scheduler.reschedule(key,next);
        scheduler.reschedule(new ScheduleKey(s.clientId(),getName(),"result:"+id+":"+d.nextAt(),""),now+15000);
    }

    private void poll(ScheduledInvocation invocation,String id,long at) {
        var key=invocation.key();
        var p=rows.pending(invocation.tenantId(),key.clientId(),id,at);
        if(p==null) return;
        var s=new OwnerScope(invocation.tenantId(),key.clientId(),p.owner());
        long now=System.currentTimeMillis();
        if(now>=ToolSchedules.endExclusive(p.endDate()) || now>=at+86400000L) {
            rows.finish(s,id,p,"PENDING","TIMEOUT"); return;
        }
        var results=rows.results(s,p);
        if(results.size()!=1) { rows.finish(s,id,p,"PENDING","INVALID_OUTPUT"); return; }
        var r=results.getFirst();
        if("failed".equals(r.status())) { rows.finish(s,id,p,"PENDING","REVIEW_FAILED"); return; }
        if("DEAD".equals(r.bootstrap()) || r.step()!=null && FAILED.contains(r.step())) {
            rows.finish(s,id,p,"PENDING","FAILED"); return;
        }
        if("pending".equals(r.status())) { scheduler.reschedule(key,now+60000); return; }
        String content;
        try { content=matters.readAccepted(s,p,r); }
        catch(IOException | PersonalWorkspaceExecutionService.Failure unavailable) { content=null; }
        if(content==null) { rows.finish(s,id,p,"PENDING","INVALID_OUTPUT"); return; }
        // A pause, deletion, edit or newer occurrence invalidates PENDING. Commit before external IO.
        boolean claimed=Boolean.TRUE.equals(transaction.execute(status -> {
            if(!p.persona().equals(rows.persona(s.tenantId(),s.clientId(),s.ownerJiacn(),p.agent()))) {
                rows.finish(s,id,p,"PENDING","UNBOUND"); return false;
            }
            return rows.finish(s,id,p,"PENDING","SENDING")==1;
        }));
        if(claimed) rows.finish(s,id,p,"SENDING",gateway.deliver(s,id,p,content));
    }
}
