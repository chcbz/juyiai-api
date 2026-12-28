package cn.jia.agent.team;
import java.util.*;
/** Owner only. The implementation always takes the task lock, validates payer and current authorization. */
public interface TeamReview {
    record Accept(String deliveryId,long expectedTaskVersion,long expectedDeliveryVersion,long expectedAssignmentRevision,
                  String batchSha256,String planId,long allocationRevision,String allocationDigest) {}
    record Receipt(String operationId,String taskId,String deliveryId,String taskState,long taskVersion,String deliveryState,long deliveryVersion) {}
    /** Fully projected context schemaVersion 3 incl. currentDelivery.items with authorized source links, history and nullable pendingOperation. */
    Map<String,Object> context(TeamScope scope,String payer);
    /** Read only the verified current formal text; no execution drafts, history or manifest. */
    Map<String,Object> results(TeamScope scope,String payer,String deliveryId);
    Receipt accept(TeamScope scope,String payer,String key,Accept command);
    Receipt receipt(TeamScope scope,String payer,String key,String operationId);
    /** Joined SQL only under the existing task lock. CLOSE calls submitted on formal delivery, requires complete before accept. */
    interface Thread {
        void submitted(TeamState.Current current,TeamAccess.Delivery delivery,Map<String,String> artifactIdsByPort);
        boolean complete(TeamState.Current current,TeamAccess.Delivery delivery,Map<String,String> artifactIdsByPort);
    }
}
