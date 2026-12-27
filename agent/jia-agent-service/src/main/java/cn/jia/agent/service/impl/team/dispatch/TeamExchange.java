package cn.jia.agent.service.impl.team.dispatch;
import cn.jia.agent.team.TeamState.Current;
import java.util.*;
public final class TeamExchange {
    private TeamExchange() {}
    public record Asset(String refId,String kind,String version,String mime,byte[] bytes,String port,String deliveryId) {
        public Asset { bytes=bytes.clone(); }
        @Override public byte[] bytes(){return bytes.clone();}
        @Override public String toString(){return "Asset[private]";}
    }
    public record Seal(String nodeId,String workItemId,int attemptNo,String executionId,String runId,
                       String bindingDigest,String inputDigest,String decisionDigest,String receiptId,
                       Map<String,Object> evidence,List<Asset> outputs) {
        public Seal { evidence=Map.copyOf(evidence); outputs=List.copyOf(outputs); }
        @Override public String toString(){return "Seal[private]";}
    }
    /** Implemented by CLOSE. Called after requireTarget. No SOURCE (NATIVE owns); only authorized and required UPSTREAM, DECISION, RETAINED, INSTRUCTION for this node. */
    public interface Projection { List<Asset> inputs(Current current,String nodeId); }
    /** Implemented by NATIVE. Revalidate STAGED evidence/bytes and original dual fence including sealing timestamp, current S/G/E and active ACL. No mutation of work/attempt/run by sealed(). */
    public interface Gateway {
        Seal sealed(Current current,String executionId);
        /** Called by CLOSE before terminal cancellation, retire attempts and withdraw unused permits; unknown costs remain pending. */
        void cancel(Current current);
    }
}
