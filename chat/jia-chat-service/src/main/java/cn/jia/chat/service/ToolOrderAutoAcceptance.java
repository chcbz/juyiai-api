package cn.jia.chat.service;

import cn.jia.agent.service.TaskResultActionService;
import cn.jia.agent.service.PersonalWorkspaceExecutionService.OwnerScope;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.TaskScheduler;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** Only new, explicitly opted-in fixed orders. The original submission and review services own all mutations. */
@Component
@ConditionalOnProperty(prefix="chat",name={"delivery-review.enabled","selected-output-finalization.enabled"},havingValue="true")
public class ToolOrderAutoAcceptance {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ToolOrderAutoAcceptance.class);
    private final JdbcTemplate db;
    private final TaskResultActionService actions;
    private final ChatSelectedOutputFinalizationService submissions;
    private final ChatTaskDeliveryReviewReadService batches;
    private final ChatTaskDeliveryReviewService reviews;
    private final org.springframework.context.ApplicationEventPublisher activity;
    ToolOrderAutoAcceptance(JdbcTemplate db,ChatSelectedOutputFinalizationService submissions,ChatTaskDeliveryReviewReadService batches,ChatTaskDeliveryReviewService reviews,org.springframework.context.ApplicationEventPublisher activity,TaskResultActionService actions){
        this.actions=actions;
        this.activity=activity;this.db=db;this.submissions=submissions;this.batches=batches;this.reviews=reviews;
    }
    record Order(String key,String task,String tenant,String client,String owner,String action){}
    record Source(String request,String step,String conversation,long revision,String output,String hash,String execution,String target){}
    // The bootstrap outbox identifies the *original* request; a later turn in the same task is not eligible.
    static final String SOURCE="""
        SELECT s.request_id,s.step_id,s.conversation_id,s.assignment_revision,a.output_id,a.sha256,l.execution_id,s.target_agent_id
        FROM agent_task_bounty_bootstrap_outbox b JOIN chat_interaction_step s
          ON s.tenant_id=b.tenant_id AND s.client_id=b.client_id AND s.owner_jiacn=b.owner_jiacn
          AND s.request_id=b.admitted_request_id AND s.conversation_id=b.admitted_conversation_id AND s.task_id=b.task_id
          AND s.assignment_revision=b.assignment_revision AND s.grant_id=b.grant_id AND s.step_number=1 AND s.kind='EXECUTE'
        JOIN chat_step_execution_link l ON l.tenant_id=s.tenant_id AND l.client_id=s.client_id AND l.owner_jiacn=s.owner_jiacn AND l.step_id=s.step_id
        JOIN agent_personal_workspace_execution_output o ON o.execution_id=l.execution_id AND o.tenant_id=s.tenant_id AND o.client_id=s.client_id AND o.owner_jiacn=s.owner_jiacn
        LEFT JOIN chat_conversation_asset a ON a.execution_id=l.execution_id AND a.tenant_id=s.tenant_id AND a.client_id=s.client_id AND a.owner_jiacn=s.owner_jiacn AND a.step_id=s.step_id AND a.request_id=s.request_id AND a.conversation_id=s.conversation_id AND a.output_id=o.output_id AND a.sha256=o.content_hash
        WHERE b.source_business_action_id=? AND b.task_id=? AND b.tenant_id=? AND b.client_id=? AND b.owner_jiacn=? AND b.status='ADMITTED'
          AND s.state='RESULT_COMMITTED' AND l.state='RESULT_COMMITTED' AND o.output_state='COMMITTED'
        """;
    // Discovery only: a later turn must not repeatedly wake a failed original request. SOURCE below remains authoritative.
    // Match the indexed outbox collation on the order side; binary casts here force a scan per order.
    static final String READY="""
        SELECT operation_sha,task_id,tenant_id,client_id,owner_jiacn,result_action FROM agent_quick_tool_order q
        WHERE acceptance_status='pending' AND acceptance_mode='auto' AND next_review_at<=?
          AND EXISTS (
            SELECT 1 FROM agent_task_bounty_bootstrap_outbox b
            JOIN chat_interaction_step s ON s.tenant_id=b.tenant_id AND s.client_id=b.client_id
              AND s.owner_jiacn=b.owner_jiacn AND s.task_id=b.task_id AND s.request_id=b.admitted_request_id
              AND s.conversation_id=b.admitted_conversation_id AND s.assignment_revision=b.assignment_revision
              AND s.grant_id=b.grant_id AND s.step_number=1 AND s.kind='EXECUTE' AND s.state='RESULT_COMMITTED'
            WHERE b.tenant_id=q.tenant_id COLLATE utf8mb4_0900_bin
              AND b.client_id=q.client_id COLLATE utf8mb4_0900_bin
              AND b.owner_jiacn=q.owner_jiacn COLLATE utf8mb4_0900_bin
              AND b.task_id=BINARY q.task_id AND b.status='ADMITTED'
              AND b.source_business_action_id=CONVERT(CONCAT('ASSIGN_AND_START:fixed-tool-',q.operation_sha) USING utf8mb4) COLLATE utf8mb4_0900_bin)
        """;
    private static final RowMapper<Order> ORDER=(r,i)->new Order(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6));

    // Wake outside the projection transaction. Missed hints and lease expiry use the same durable scan.
    @Async
    @TransactionalEventListener
    public void onProjection(ChatBountyAssetProjector.TaskProjectionCommitted hint){
        long now=System.currentTimeMillis();
        review(db.query(READY+" AND tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?",ORDER,
                now,hint.tenant(),hint.client(),hint.owner(),hint.task()),now);
    }
    // Use the existing scheduler only. Fixed-tenant processes do not enable background scheduling.
    private TaskScheduler scheduler;
    private final AtomicBoolean followUp=new AtomicBoolean();
    @Autowired(required=false)
    void setScheduler(TaskScheduler scheduler){this.scheduler=scheduler;}

    @Scheduled(fixedDelay=15000)
    public void drain(){
        long now=System.currentTimeMillis();
        var orders=db.query(READY+" ORDER BY next_review_at,operation_sha LIMIT 8",ORDER,now);
        review(orders,now);
        // Keep the previous catch-up cadence only while batches are full.
        if(orders.size()==8 && followUp.compareAndSet(false,true)){
            if(!schedule(System.currentTimeMillis()+2000,()->{
                followUp.set(false);
                drain();
            }))followUp.set(false);
        }
    }
    private boolean schedule(long due,Runnable work){
        if(scheduler==null)return false;
        try{scheduler.schedule(work,Instant.ofEpochMilli(due));return true;}
        catch(org.springframework.core.task.TaskRejectedException rejected){
            LOG.warn("Tool acceptance wake rejected; durable recovery will retry");
            return false;
        }
    }
    static final String RETRY=READY+" AND q.operation_sha=?";
    private void retry(String key){
        long now=System.currentTimeMillis();
        review(db.query(RETRY,ORDER,now,key),now);
    }
    void review(List<Order> orders,long now){
        for(var o:orders){
            String key=o.key;
            long due=now+5000;
            if(db.update("UPDATE agent_quick_tool_order SET next_review_at=? WHERE operation_sha=? AND acceptance_status='pending' AND next_review_at<=?",due,key,now)!=1)continue;
            try{
                if(!needsRetry(o))continue;
            }catch(TaskResultActionService.Pending waiting){
                // Pending is not a failure. Retry at the existing lease boundary.
            }catch(RuntimeException e){
                LOG.warn("Tool acceptance retry task={} cause={}",o.task,e.getClass().getSimpleName());
                due=now+15000;
                db.update("UPDATE agent_quick_tool_order SET next_review_at=?,review_attempts=review_attempts+1,acceptance_status=IF(review_attempts>=20,'failed','pending') WHERE operation_sha=? AND acceptance_status='pending'",due,key);
                changed(o);
            }
            // Retain only the operation key. Re-read eligibility and claim again on every wake.
            schedule(due,()->retry(key));
        }
    }
    boolean executeResult(Order o,Source s){
        if(o.action==null)return true;
        var artifact=new TaskResultActionService.Artifact(o.task,s.execution,s.conversation,s.target,s.output,s.hash);
        return actions.execute(new OwnerScope(o.tenant,o.client,o.owner),o.key,o.action,artifact);
    }
    private boolean needsRetry(Order o){
        var source=db.query(SOURCE,(r,i)->new Source(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8)),"ASSIGN_AND_START:fixed-tool-"+o.key,o.task,o.tenant,o.client,o.owner);
        if(source.isEmpty())return true;
        if(source.size()!=1){fail(o);return false;} // Fixed order declares one artifact. Never select an arbitrary output.
        var s=source.getFirst();if(s.output==null)return true;
        if(!executeResult(o,s)){fail(o);return false;}
        var owner=new ChatDeliveryReviewContract.Scope(o.tenant,o.client,o.owner);
        var scope=new ChatSelectedOutputFinalizationService.Scope(o.tenant,o.client,o.owner);
        var key="tool-submit-"+o.key;
        var selected=List.of(new ChatSelectedOutputFinalizationService.Selection(s.request,s.step,s.output,s.hash,"工具成果","RESULT"));
        ChatSelectedOutputFinalizationService.Receipt submission;
        try{submission=submissions.getByKey(scope,o.task,key);}catch(ChatSelectedOutputFinalizationStore.Missing absent){submission=null;}
        if(submission==null || !"completed".equals(submission.state())){
            if(submission!=null && (!selected.equals(submission.selectedOutputs()) || ("failed".equals(submission.state())&&!submission.retryable()))){fail(o);return false;}
            var version=submission==null?batches.read(owner,o.task).taskVersion():submission.expectedTaskVersion();
            submission=submissions.submit(scope,o.task,key,new ChatSelectedOutputFinalizationService.Command(Long.parseLong(version),s.revision,s.conversation,"工具成果",selected));
        }
        if(!"completed".equals(submission.state())||!"SUBMITTED".equals(submission.stage()))return true;
        if(!selected.equals(submission.selectedOutputs())){fail(o);return false;}
        var reviewKey="tool-accept-"+o.key;
        ChatDeliveryReviewContract.Receipt receipt;
        try{receipt=reviews.byKey(owner,o.task,reviewKey);}catch(ChatDeliveryReviewContract.Missing absent){receipt=null;}
        if(receipt==null||"PROCESSING".equals(receipt.state())){
            var context=batches.read(owner,o.task);var batch=context.currentDelivery();
            if(batch==null||!Objects.equals(batch.deliveryId(),submission.deliveryId())||!orderedResult(batch,s)||!Long.toString(s.revision).equals(context.assignmentRevision())){fail(o);return false;}
            if(receipt==null&&!batch.allowedActions().contains("ACCEPT"))return true;
            receipt=reviews.accept(owner,o.task,reviewKey,new ChatDeliveryReviewContract.Accept(batch.deliveryId(),Long.parseLong(context.taskVersion()),Long.parseLong(batch.deliveryVersion()),s.revision,batch.batchSha256()));
        }
        if("COMMITTED".equals(receipt.state()) && "ACCEPT".equals(receipt.decision()) && submission.deliveryId().equals(receipt.deliveryId())) {
            db.update("UPDATE agent_quick_tool_order SET acceptance_status='accepted',accepted_output_id=?,accepted_hash=? WHERE operation_sha=? AND acceptance_status='pending'",s.output,s.hash,o.key);changed(o);
        } else if("PROCESSING".equals(receipt.state()))return true;
        else fail(o);
        return false;
    }
    static boolean orderedResult(ChatTaskDeliveryReviewReadService.Batch batch, Source s){
        var results=batch.items().stream().filter(item->!"MANIFEST".equals(item.displayRole())).toList();
        if(results.size()!=1)return false;
        var item=results.getFirst();return "RESULT".equals(item.displayRole()) && s.hash.equals(item.contentHash()) &&
            java.util.Map.of("kind","CONVERSATION_OUTPUT","requestId",s.request,"stepId",s.step,"outputId",s.output).equals(item.source());
    }
    private void changed(Order o){try{activity.publishEvent(new TaskActivityChanged(o.tenant,o.client,o.owner,o.task));}catch(RuntimeException ignored){LOG.debug("Activity notice unavailable for {}",o.task);}}
    private void fail(Order o){db.update("UPDATE agent_quick_tool_order SET acceptance_status='failed' WHERE operation_sha=? AND acceptance_status='pending'",o.key);changed(o);}
}
