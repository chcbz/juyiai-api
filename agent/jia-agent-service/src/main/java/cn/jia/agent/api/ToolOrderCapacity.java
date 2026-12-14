package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.HashMap;
import java.util.Map;
import static cn.jia.agent.position.PositionSkillException.require;

/** Local transaction bulkhead plus a bounded signal from the target's execution queue.
 * The queue is asynchronous: this is backpressure, not a distributed reservation. */
final class ToolOrderCapacity {
    private record Owner(String tenant,String client,String user) {}
    private final Map<Owner,Integer> submitting=new HashMap<>();
    private int total;
    private final int slots,page;
    // Bridge the short interval between committing a task and publishing its execution.
    // Not a durable lease: a failed dispatch must not consume capacity indefinitely.
    private static final long BRIDGE_NANOS=TimeUnit.SECONDS.toNanos(2);
    private final LongSupplier clock;
    private final List<Reservation> reservations=new ArrayList<>();
    static final class Reservation {
        private final Owner owner;
        private final String target;
        private volatile String task;
        private Long committedAt;
        private Reservation(Owner owner,String target){this.owner=owner;this.target=target;}
        void bind(String taskId){task=taskId;}
    }
    ToolOrderCapacity(int slots,int page){this(slots,page,System::nanoTime);}
    ToolOrderCapacity(int slots,int page,LongSupplier clock){this.slots=slots;this.page=page;this.clock=clock;}

    Reservation admit(Actor actor,String target,JdbcTemplate db){
        var owner=new Owner(actor.tenantId(),actor.clientId(),actor.ownerJiacn());
        if(!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("Tool admission requires the receipt transaction");
        var entry=new Reservation(owner,target);
        synchronized(this){
            int current=submitting.getOrDefault(owner,0);
            require(total<slots && current<Math.max(1,slots/2),429,"TOOL_QUEUE_BUSY");
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
                @Override public void afterCompletion(int status){release(entry,status);}
            });
            submitting.put(owner,current+1);total++;
        }
        // idx_pwex_native_work. QUEUED includes leased executions. Terminal rows and
        // manual acceptance backlog do not occupy a slot. No business row locks here.
        var queued=db.queryForList("""
                SELECT owner_jiacn,task_id FROM agent_personal_workspace_execution
                 WHERE tenant_id=? AND client_id=? AND target_agent_id=?
                   AND execution_mode='CONVERSATION' AND execution_state='QUEUED'
                   AND execution_protocol_version=6 AND business_scope='TASK'
                 LIMIT ?
                """,actor.tenantId(),actor.clientId(),target,page);
        reserve(entry,queued);
        return entry;
    }
    // No JDBC calls under the monitor. Count an entry only once even when another
    // transaction can see the task and our snapshot still predates publication.
    private synchronized void reserve(Reservation entry,List<Map<String,Object>> queued){
        long now=clock.getAsLong();
        reservations.removeIf(r->r.committedAt!=null && now-r.committedAt>=BRIDGE_NANOS);
        var owner=entry.owner;
        int depth=queued.size();
        long own=queued.stream().filter(row->owner.user.equals(row.get("owner_jiacn"))).count();
        for(var r:reservations){
            if(!r.target.equals(entry.target) || !r.owner.tenant.equals(owner.tenant) || !r.owner.client.equals(owner.client))continue;
            String task=r.task;
            if(task!=null && queued.stream().anyMatch(row->task.equals(row.get("task_id"))))continue;
            depth++;
            if(owner.equals(r.owner))own++;
        }
        require(depth<page && own<Math.max(1,slots-1),429,"TOOL_QUEUE_BUSY");
        reservations.add(entry);
    }
    private synchronized void release(Reservation entry,int status){
        if(status==TransactionSynchronization.STATUS_COMMITTED && entry.task!=null)entry.committedAt=clock.getAsLong();
        else reservations.remove(entry);
        submitting.computeIfPresent(entry.owner,(k,n)->n==1?null:n-1);total--;
    }
}
