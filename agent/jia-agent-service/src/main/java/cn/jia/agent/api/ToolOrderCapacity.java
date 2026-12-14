package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
    ToolOrderCapacity(int slots,int page){this.slots=slots;this.page=page;}

    void admit(Actor actor,String target,JdbcTemplate db){
        var owner=new Owner(actor.tenantId(),actor.clientId(),actor.ownerJiacn());
        if(!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("Tool admission requires the receipt transaction");
        synchronized(this){
            int current=submitting.getOrDefault(owner,0);
            require(total<slots && current<Math.max(1,slots/2),429,"TOOL_QUEUE_BUSY");
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
                @Override public void afterCompletion(int status){release(owner);}
            });
            submitting.put(owner,current+1);total++;
        }
        // idx_pwex_native_work. QUEUED includes leased executions. Terminal rows and
        // manual acceptance backlog do not occupy a slot. No business row locks here.
        var queued=db.queryForList("""
                SELECT owner_jiacn FROM agent_personal_workspace_execution
                 WHERE tenant_id=? AND client_id=? AND target_agent_id=?
                   AND execution_mode='CONVERSATION' AND execution_state='QUEUED'
                   AND execution_protocol_version=6 AND business_scope='TASK'
                 LIMIT ?
                """,String.class,actor.tenantId(),actor.clientId(),target,page);
        require(queued.size()<page && queued.stream().filter(actor.ownerJiacn()::equals).count()<Math.max(1,slots-1),
                429,"TOOL_QUEUE_BUSY");
    }
    private synchronized void release(Owner owner){
        submitting.computeIfPresent(owner,(k,n)->n==1?null:n-1);total--;
    }
}
