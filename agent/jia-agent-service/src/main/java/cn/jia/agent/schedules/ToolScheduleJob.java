package cn.jia.agent.schedules;

import cn.jia.agent.mapper.ToolScheduleMapper;
import cn.jia.agent.mapper.ToolScheduleMapper.Dispatch;
import cn.jia.agent.position.PositionSkillException;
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
public final class ToolScheduleJob implements ScheduledJobHandler {
    private final ToolScheduleMapper rows;
    private final ScheduleService scheduler;
    private final FixedTenantAdmissionPolicy scope;
    private final TransactionTemplate transaction;
    private final ScheduledOrders matters;

    public ToolScheduleJob(ToolScheduleMapper rows, ScheduleService scheduler, FixedTenantAdmissionPolicy scope,
                           PlatformTransactionManager manager, ScheduledOrders matters) {
        this.rows=rows; this.scheduler=scheduler; this.scope=scope; this.matters=matters;
        transaction=new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
    }
    @Override public String getName() { return ToolSchedules.HANDLER; }

    @Override public void executeScheduled(ScheduledInvocation invocation) {
        var key=invocation.key(); String id=key.businessKey();
        scope.requireAdmitted(invocation.tenantId(),key.clientId());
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
        String decision=switch(outcome) {
            case "CREATED" -> "CREATED";
            case "SKIPPED", "EXPIRED" -> "SKIPPED";
            case "UNBOUND", "UNAVAILABLE" -> "REJECTED";
            default -> throw new IllegalStateException("Unknown occurrence outcome");
        };
        if (decision.equals("CREATED") != (task!=null)) throw new IllegalStateException("Invalid occurrence task");
        String snapshot=cn.jia.agent.service.SkillCanonicalJson.write(java.util.Map.of(
                "input",d.input(),"agentId",d.agent(),"code",d.code(),"publicationSha",d.sha(),"revision",d.revision()));
        rows.recordRun(s,id,d,java.util.UUID.randomUUID().toString(),System.currentTimeMillis(),decision,
                task==null?outcome:null,task,snapshot,cn.jia.agent.position.PositionSkillService.hash(snapshot));
        if(rows.advance(s,id,d.nextAt(),next,state,outcome,task)!=1) throw new IllegalStateException("Occurrence changed");
    }

    private void start(ScheduledInvocation invocation,String id) {
        long now=System.currentTimeMillis();
        var key=invocation.key();
        var d=rows.due(invocation.tenantId(),key.clientId(),id,now);
        if(d==null) return;
        var s=new OwnerScope(invocation.tenantId(),key.clientId(),d.owner());
        var calculator=ToolSchedules.compile(d.period(),d.endDate(),ToolSchedules.decode(d.ruleJson())).calculator();
        long end=calculator.endExclusive();
        if(now>=end) { advance(s,id,d,null,"ENDED","EXPIRED",null); return; }
        var decision=calculator.advance(d.nextAt(),now,d.completed());
        Long next=decision.next();
        if(!decision.emit()) {
            advance(s,id,d,next,next==null?"ENDED":"ACTIVE","SKIPPED",null);
            if(next!=null) scheduler.reschedule(key,next);
            return;
        }
        if(!d.persona().equals(rows.persona(s.tenantId(),s.clientId(),s.ownerJiacn(),d.agent()))) {
            advance(s,id,d,null,"PAUSED","UNBOUND",null); return;
        }
        String task;
        try { task=matters.place(s,id,d); }
        catch(PositionSkillException failure) {
            if(failure.status()>=500) throw failure;
            throw new OrderRejected(d,failure);
        }
        advance(s,id,d,next,next==null?"ENDED":"ACTIVE","CREATED",task);
        if(next!=null) scheduler.reschedule(key,next);
    }
}
