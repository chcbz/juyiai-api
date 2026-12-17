package cn.jia.agent.schedules;

import cn.jia.agent.mapper.CommissionMapper;
import cn.jia.agent.mapper.CommissionMapper.*;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.AgentTaskCreationOperationService;
import cn.jia.agent.service.AgentTaskExecutionGrantException;
import cn.jia.agent.service.AgentTaskExecutionGrantService;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.recommendation.IndependentTaskQuotes;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.ScheduleRule;
import cn.jia.task.scheduling.ScheduleService;
import cn.jia.task.scheduling.ScheduledInvocation;
import cn.jia.task.scheduling.ScheduledJobHandler;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import static cn.jia.agent.position.PositionSkillService.hash;

@Component
@ConditionalOnProperty(name={"cyf.task.scheduling.enabled","jia.agent.commissions.enabled"},havingValue="true")
public final class CommissionJob implements ScheduledJobHandler {
    private final CommissionMapper rows;
    private final CommissionPlans plans;
    private final ScheduleService scheduler;
    private final FixedTenantAdmissionPolicy process;
    private final TransactionTemplate tx;
    private final CommissionDispatch dispatch;
    public CommissionJob(CommissionMapper rows,CommissionPlans plans,ScheduleService scheduler,FixedTenantAdmissionPolicy process,
                         PlatformTransactionManager manager,AgentTaskCreationOperationService creation,IndependentTaskQuotes quotes,
                         AgentTaskExecutionGrantService grants) {
        this.rows=rows;this.plans=plans;this.scheduler=scheduler;this.process=process;
        this.dispatch=new CommissionDispatch(rows,creation,quotes,grants);
        tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
    }
    public record Once(String revision,String parentRunId,String priceWen,Boolean confirmed,Boolean autoAcceptance) {}
    public record Placed(String planId,String runId,String taskId,String triggerKind) {}
    public Placed runNow(cn.jia.agent.hosting.HostingRentHttp.Actor actor,String ref,String key,Once body) {
        var s=plans.scope(actor);
        PositionSkillException.require(ToolSchedules.clean(key,100),400,"INVALID_KEY");
        return tx.execute(status->{
            var p=plans.lock(s,actor.actorId(),ref);
            var input=hash(CommissionPlans.canonical(List.of(actor.actorId(),body)));
            var prior=rows.receipt(s,"COMMISSION_ONCE",ref,hash(key));
            if(prior!=null) {
                PositionSkillException.require(prior.inputHash().equals(input),409,"IDEMPOTENCY_CONFLICT");
                return new tools.jackson.databind.ObjectMapper().readValue(prior.resultJson(),Placed.class);
            }
            PositionSkillException.require(Boolean.TRUE.equals(body.confirmed()) && Boolean.FALSE.equals(body.autoAcceptance()) && (CommissionPlans.bounded(p.templateJson()) || "1".equals(body.priceWen())),422,"CONSENT_REQUIRED");
            PositionSkillException.require((Set.of("ACTIVE","PAUSED").contains(p.state()) || body.parentRunId()!=null && "ENDED".equals(p.state())) && Long.toString(p.revision()).equals(body.revision()),409,"REVISION_CONFLICT");
            PositionSkillException.require(p.bindingSha().equals(rows.binding(s,p.agent())) && p.digest().equals(CommissionPlans.digest(s,p.payer(),p.bindingSha(),p.templateJson(),p.ruleJson()))
                    && p.agent().equals(ToolSchedules.decode(p.templateJson()).get("agentId")),422,"UNBOUND");
            PositionSkillException.require(rows.inProgress(s,p.id())==0,409,"PRIOR_OPEN");
            String parent=body.parentRunId();
            PositionSkillException.require(parent==null || rows.redoable(s,p.payer(),p.id(),parent)==1,409,"RUN_NOT_REDOABLE");
            var result=dispatch.once(s,p,hash(key),CommissionPlans.positive(body.priceWen()));
            var ack=new Placed(ref,UUID.randomUUID().toString(),result.task(),parent==null?"MANUAL":"REDO");
            var snapshot=CommissionPlans.canonical(Map.of("template",ToolSchedules.decode(p.templateJson()),"priceWen",Long.toString(result.amount()),"limitWen",body.priceWen(),"quoteMethod",result.method(),"fileVersion",result.fileVersion(),"confirmed",true,"autoAcceptance",false,"policyDigest",p.digest()));
            long now=System.currentTimeMillis();
            rows.manual(s,p,ack.runId(),"ONCE:"+hash(key),parent,now,result,snapshot,hash(snapshot));
            rows.receiptOf(s,"COMMISSION_ONCE",ref,hash(key),input,CommissionPlans.canonical(ack),now);
            return ack;
        });
    }
    @Override public String getName(){return CommissionPlans.HANDLER;}
    private static final class Rejected extends RuntimeException {
        final Plan p;
        Rejected(Plan p,String reason) {super(reason);this.p=p;}
    }
    private Plan due(ScheduledInvocation invocation) {
        var key=invocation.key();return rows.due(invocation.tenantId(),key.clientId(),key.businessKey(),System.currentTimeMillis());
    }
    @Override public void executeScheduled(ScheduledInvocation invocation) {
        var key=invocation.key();process.requireAdmitted(invocation.tenantId(),key.clientId());
        if(!getName().equals(key.handler()) || !"0".equals(invocation.tenantId())) throw new IllegalArgumentException();
        try {
            tx.executeWithoutResult(status->{
                var p=due(invocation);if(p==null)return;
                var s=new OwnerScope(invocation.tenantId(),key.clientId(),p.owner());
                if(rows.decided(s,p)!=0 || !p.digest().equals(CommissionPlans.digest(s,p.payer(),p.bindingSha(),p.templateJson(),p.ruleJson()))
                        || !p.agent().equals(ToolSchedules.decode(p.templateJson()).get("agentId")))throw new IllegalStateException("Commission integrity mismatch");
                start(s,p);
            });
        } catch(Rejected failure) {
            // All task, grant and charge writes are rolled back before recording a definitive rejection.
            tx.executeWithoutResult(status->{
                var p=due(invocation);if(!failure.p.equals(p))return;
                var s=new OwnerScope(invocation.tenantId(),key.clientId(),p.owner());
                if(rows.decided(s,p)!=0)throw new IllegalStateException("Occurrence reconciliation required");
                finish(s,p,null,"REJECTED",failure.getMessage(),null);
            });
        }
    }
    private void start(OwnerScope s,Plan p) {
        long now=System.currentTimeMillis();var rule=ScheduleRule.parse(ToolSchedules.decode(p.ruleJson()));
        var calc=rule.calculator();var decision=calc.advance(p.nextAt(),now,p.completed());
        if(!decision.emit()) {
            finish(s,p,null,"SKIPPED",now>=calc.endExclusive()?"EXPIRED":"MISSED",decision.next());return;
        }
        var a=rows.lockAuthority(s,p);Result result;
        try {
            CommissionDispatch.validate(p,a,now);
            if(!p.bindingSha().equals(rows.binding(s,p.agent())))throw new Rejected(p,"UNBOUND");
            if(rows.inProgress(s,p.id())>0) {
                finish(s,p,null,"SKIPPED","PRIOR_OPEN",calc.next(now,p.completed()));return;
            }
            result=dispatch.place(s,p,a);
        } catch(PositionSkillException failure) {
            if(failure.status()!=422)throw failure;
            throw new Rejected(p,failure.getMessage());
        } catch(IndependentTaskQuotes.NotFound denied) {throw new Rejected(p,"ACCESS_REVOKED");}
        catch(AgentTaskExecutionGrantException failure) {
            switch(failure.reason()) {
                case TASK_FUNDS_INSUFFICIENT -> throw new Rejected(p,"INSUFFICIENT_BALANCE");
                case TASK_DELIBERATION_NOT_READY -> throw new Rejected(p,"CAPABILITY_CHANGED");
                case TASK_QUOTE_UNAVAILABLE -> throw new Rejected(p,"PRICE_UNKNOWN");
                default -> throw failure;
            }
        }
        finish(s,p,result,"CREATED",null,decision.next());
        if(System.currentTimeMillis()>=a.expires())throw new Rejected(p,"SPEND_EXPIRED");
    }
    private void finish(OwnerScope s,Plan p,Result result,String decision,String reason,Long next) {
        var snapshot=SkillCanonicalJson.write(Map.of("template",ToolSchedules.decode(p.templateJson()),"rule",ToolSchedules.decode(p.ruleJson()),
                "revision",Long.toString(p.revision()),"execution",result==null?Map.of():Map.of("priceWen",Long.toString(result.amount()),"quoteMethod",result.method(),"fileVersion",result.fileVersion()),"policyDigest",p.digest()));
        long now=System.currentTimeMillis();String state="REJECTED".equals(decision)?"PAUSED":next==null?"ENDED":"ACTIVE";
        rows.record(s,p,UUID.randomUUID().toString(),now,decision,reason,result,snapshot,hash(snapshot));
        if(rows.move(s,p,state,"PAUSED".equals(state)?reason:null,next,p.completed()+(result==null?0:1),now,p.spendVersion())!=1)
            throw new IllegalStateException("Commission changed");
        if(next!=null)scheduler.reschedule(CommissionPlans.key(s,p.id()),next);
    }
}
