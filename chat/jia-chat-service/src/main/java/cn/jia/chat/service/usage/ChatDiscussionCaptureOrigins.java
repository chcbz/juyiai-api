package cn.jia.chat.service.usage;

import cn.jia.agent.service.AgentTaskExecutionGrantService;
import cn.jia.agent.service.TaskDiscussionCaptureOrigin;
import cn.jia.agent.service.TaskDiscussionCaptureLookup;
import cn.jia.agent.skill.quote.CostConfigurationObservation;
import cn.jia.chat.deliberation.*;
import cn.jia.chat.service.ChatDeliberationService;
import java.util.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** Read immutable grant-bound source facts, not current Runtime registration, task content or price. */
@Service
public class ChatDiscussionCaptureOrigins implements TaskDiscussionCaptureOrigin {
    private final ChatDispatchAuthorityMapper dispatches;private final ChatDeliberationDao turns;private final TaskDiscussionCaptureLookup members;
    private static final ObjectMapper JSON=new ObjectMapper();
    public ChatDiscussionCaptureOrigins(ChatDispatchAuthorityMapper dispatches,ChatDeliberationDao turns,TaskDiscussionCaptureLookup members) {
        this.dispatches=dispatches;this.turns=turns;this.members=members;
    }
    @Override @org.springframework.transaction.annotation.Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Original find(AgentTaskExecutionGrantService.Scope owner,String task,String agent,String turnId,String dispatchId,String captureId) {
        var rows=dispatches.findDispatch(owner.tenantId(),owner.clientId(),dispatchId);
        if(rows==null||rows.isEmpty())return null;
        if(rows.size()!=1)throw new IllegalStateException("Ambiguous original CHAT dispatch");
        var row=rows.getFirst();
        if(!owner.tenantId().equals(row.getTenantId())||!owner.clientId().equals(row.getClientId())||!owner.ownerJiacn().equals(row.getOwnerJiacn())
                ||!turnId.equals(row.getTurnId())||!dispatchId.equals(row.getDispatchId())||!"SENT".equals(row.getStatus())
                ||row.getTaskGrantId()==null||row.getTaskGrantVersion()==null)return null;
        var turn=turns.findTurn(owner.tenantId(),owner.ownerJiacn(),owner.clientId(),turnId);
        if(turn==null||!dispatchId.equals(turn.getDispatchId())||!agent.equals(turn.getTargetAgentId()))return null;
        var payload=JSON.readValue(row.getPayloadJson(),Map.class);
        if(!"CHAT".equals(payload.get("route"))||!"bounty".equals(payload.get("conversationScopeType"))||!task.equals(payload.get("taskId"))
                ||!agent.equals(payload.get("targetAgentId"))||!turnId.equals(payload.get("turnId"))||!dispatchId.equals(payload.get("dispatchId"))
                ||!Objects.equals(turn.getConversationId(),payload.get("conversationId"))||turn.getContextDigest()==null
                ||!turn.getContextDigest().equals(payload.get("contextHash"))||!Objects.equals(turn.getSnapshotId(),payload.get("contextSnapshotId")))return null;
        if(!(payload.get("factsManifest") instanceof Map<?,?> facts)||!(payload.get("sourceVector") instanceof Map<?,?> vector)
                ||!List.of(agent).equals(facts.get("participantAgentIds"))||facts.containsKey("materialsInput")
                ||!Map.of("protocol","METERED_CAPTURE_V2","captureId",captureId).equals(facts.get("taskUsageCapture")))return null;
        if(!turn.getContextDigest().equals(ChatDeliberationService.digest(Map.of("sourceVector",vector,"facts",facts))))
            throw new IllegalStateException("Damaged original CHAT context");
        if(!(facts.get("taskAuthority") instanceof Map<?,?> grant)||!Objects.equals(row.getTaskGrantId(),grant.get("grantId"))
                ||!row.getTaskGrantVersion().toString().equals(grant.get("grantVersion")))return null;
        var request=turns.findRequest(owner.tenantId(),owner.ownerJiacn(),owner.clientId(),turn.getRequestId());
        if(request==null||request.getRequestDigest()==null||!request.getRequestDigest().matches("sha256:[0-9a-f]{64}")
                ||!members.enrolled(owner,task,turnId,dispatchId,request.getRequestDigest().substring(7),captureId))return null;
        if(!facts.containsKey("discussionCostConfiguration"))return null;
        if(!(facts.get("discussionCostConfiguration") instanceof Map<?,?> config))throw new IllegalStateException("Damaged original discussion configuration");
        return new Original(turn.getContextDigest().substring(7),CostConfigurationObservation.fromCanonical(config));
    }
}
