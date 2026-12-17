package cn.jia.agent.schedules;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.mapper.CommissionMapper;
import cn.jia.agent.mapper.CommissionMapper.*;
import cn.jia.agent.service.AgentTaskCreationOperationService;
import cn.jia.agent.service.AgentTaskExecutionGrantService;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.recommendation.IndependentTaskQuotes;
import cn.jia.economy.task.TaskQuoteBatches;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import static cn.jia.agent.position.PositionSkillService.hash;
import static cn.jia.agent.position.PositionSkillException.require;

/** Internal only. No JWT synthesis, vendor call, automatic acceptance or action grant. */
final class CommissionDispatch {
    private final CommissionMapper rows;
    private final AgentTaskCreationOperationService creation;
    private final IndependentTaskQuotes quotes;
    private final AgentTaskExecutionGrantService grants;

    CommissionDispatch(CommissionMapper rows,AgentTaskCreationOperationService creation,
                       IndependentTaskQuotes quotes,AgentTaskExecutionGrantService grants) {
        this.rows=rows; this.creation=creation; this.quotes=quotes; this.grants=grants;
    }
    static int month(String zone,long ms) {
        var time=Instant.ofEpochMilli(ms).atZone(ZoneId.of(zone));
        return time.getYear()*100+time.getMonthValue();
    }
    static void validate(Plan p,Authority a,long now) {
        require(a!=null && a.id().equals(p.spendId()) && a.version()==p.spendVersion()
                && a.resource().equals(p.id()) && a.payer().equals(p.payer()) && a.digest().equals(p.digest())
                && "WEN".equals(a.currency()) && a.perRun()>0 && a.monthly()>=a.perRun() && a.terminated()==null,
                422,"SPEND_REVOKED");
        require(now>=a.effective() && now<a.expires(),422,"SPEND_EXPIRED");
    }
    static long occupied(Authority a,int month,List<Allocation> allocations) {
        long used=0;
        for(var r:allocations) {
            if(r.authority()==null || !a.zone().equals(r.zone()) || !a.payer().equals(r.payer())
                    || !a.payer().equals(r.actualPayer()) || r.quote()==null || !r.quote().equals(r.actualQuote())
                    || r.amount()<=0 || !Objects.equals(r.amount(),r.actualAmount()) || r.month()!=month
                    || r.createdAt()==null || month(a.zone(),r.createdAt())!=month) throw unverified();
            switch (r.state()==null?"":r.state()) {
                case "HELD", "CAPTURED" -> used=Math.addExact(used,r.amount());
                case "RELEASED" -> { }
                default -> throw unverified();
            }
        }
        return used;
    }
    private static IllegalStateException unverified() { return new IllegalStateException("BILLING_UNVERIFIED"); }
    static void checkLimit(Authority a,long used,long amount) {
        require(amount>0,422,"PRICE_CHANGED");
        require(amount<=a.perRun(),422,"PER_RUN_LIMIT");
        require(used>=0 && used<=a.monthly()-amount,422,"MONTH_LIMIT");
    }
    Result place(OwnerScope s,Plan p,Authority a) {
        validate(p,a,System.currentTimeMillis());
        return place(s,p,a,hash(p.id()+":"+p.nextAt()));
    }
    Result once(OwnerScope s,Plan p,String key) {
        return place(s,p,null,hash("MANUAL:"+p.id()+":"+key));
    }
    private Result place(OwnerScope s,Plan p,Authority a,String key) {
        if(!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !Objects.equals(Connection.TRANSACTION_READ_COMMITTED,TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))
            throw new IllegalStateException("Commission requires a READ COMMITTED write transaction");
        var actor=new Actor(p.payer(),s.tenantId(),s.clientId(),s.ownerJiacn());
        var t=ToolSchedules.decode(p.templateJson());
        var taskScope=new AgentTaskCreationOperationService.Scope(s.tenantId(),s.clientId(),s.ownerJiacn());
        var command=new AgentTaskCreationOperationService.CreateCommand(2,(String)t.get("title"),true,(String)t.get("instruction"),true,List.of(),true,null,List.of());
        var result=creation.create(taskScope,"sc-create-"+key,command);
        var receipt=result.receipt();
        if(result.replay() || receipt==null || receipt.schemaVersion()!=2 || !"COMMITTED".equals(receipt.state())
                || receipt.requirementRevision()!=1 || !receipt.inputRefs().isEmpty() || receipt.task()==null
                || !receipt.taskId().equals(receipt.task().getId())) throw unverified();
        String task=receipt.taskId(),version=receipt.task().getTaskVersion();
        var batch=quotes.quote(actor,task,"sc-quote-"+key,new TaskQuoteBatches.Intent(version,List.of(p.agent())));
        require(task.equals(batch.taskId()) && version.equals(batch.taskVersion()) && batch.quotes().size()==1,422,"PRICE_UNKNOWN");
        var q=batch.quotes().getFirst();
        require(p.agent().equals(q.agentId()) && q.state()==TaskQuoteBatches.State.AVAILABLE,422,"PRICE_UNKNOWN");
        // This capability is explicitly limited to the existing text-only fixed fallback, not dynamic pricing.
        long amount=q.amount().minorUnits();
        require(q.estimateSummary()!=null && "FIXED_FALLBACK".equals(q.estimateSummary().method())
                && "1".equals(q.estimateSummary().version()) && amount==1,422,"PRICE_CHANGED");
        long now=System.currentTimeMillis();
        int month=0;
        if(a!=null) {
            validate(p,a,now);month=month(a.zone(),now);
            checkLimit(a,occupied(a,month,rows.allocations(s,p.id(),month)),amount);
        }
        var scope=new AgentTaskExecutionGrantService.Scope(s.tenantId(),s.clientId(),s.ownerJiacn());
        var grant=grants.assignForDeliberation(scope,task,"sc-grant-"+key,p.agent(),Long.parseLong(version),1,
                new AgentTaskExecutionGrantService.Payment(p.payer(),q.quoteId(),q.recommendationId()));
        var c=rows.charge(s,task);
        if(grant==null || !task.equals(grant.getTaskId()) || !p.agent().equals(grant.getTargetAgentId())
                || c==null || !q.quoteId().equals(c.quote()) || !p.payer().equals(c.payer()) || !"HELD".equals(c.state())
                || !Objects.equals(amount,c.amount()) || c.createdAt()==null || (a!=null && month(a.zone(),c.createdAt())!=month)) throw unverified();
        if(a!=null) {validate(p,a,c.createdAt()); validate(p,a,System.currentTimeMillis());}
        return new Result(task,q.quoteId(),p.payer(),amount,month);
    }
}
