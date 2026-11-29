package cn.jia.chat.service.usage;

import cn.jia.agent.service.*;
import cn.jia.agent.skill.quote.CostConfigurationObservation;
import cn.jia.chat.deliberation.*;
import cn.jia.chat.service.ChatDeliberationService;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatDiscussionCaptureOriginsTest {
    final ObjectMapper json=new ObjectMapper();
    final ChatDispatchAuthorityMapper dispatches=mock(ChatDispatchAuthorityMapper.class);
    final ChatDeliberationDao turns=mock(ChatDeliberationDao.class);
    final TaskDiscussionCaptureLookup members=mock(TaskDiscussionCaptureLookup.class);
    final ChatDiscussionCaptureOrigins service=new ChatDiscussionCaptureOrigins(dispatches,turns,members);
    final AgentTaskExecutionGrantService.Scope owner=new AgentTaskExecutionGrantService.Scope("t","c","owner");
    final String h="a".repeat(64),cap="b".repeat(64);
    final CostConfigurationObservation config=new CostConfigurationObservation("discussion","context",h,h,"TASK_DISCUSSION_TEXT_V1",
            List.of(new cn.jia.economy.pricing.CostRouteReference("MODEL_RESPONSE","INFERENCE","provider","model","RESPONSES_TEXT_TOKENS_V1")));
    final Map<String,Object> facts=new HashMap<>(Map.of("participantAgentIds",List.of("agent"),"taskUsageCapture",Map.of("protocol","METERED_CAPTURE_V2","captureId",cap),
            "taskAuthority",Map.of("grantId","grant","grantVersion","1"),"discussionCostConfiguration",config.canonical()));
    final Map<String,Object> payload=new HashMap<>(Map.of("route","CHAT","conversationScopeType","bounty","taskId","task","targetAgentId","agent",
            "turnId","turn","dispatchId","dispatch","conversationId","conversation","contextSnapshotId","snapshot"));
    final ChatDispatchOutboxEntity row=new ChatDispatchOutboxEntity().setTenantId("t").setClientId("c").setOwnerJiacn("owner").setTurnId("turn")
            .setDispatchId("dispatch").setStatus("SENT").setTaskGrantId("grant").setTaskGrantVersion(1L);
    final ChatTurnEntity turn=new ChatTurnEntity().setDispatchId("dispatch").setTargetAgentId("agent").setConversationId("conversation")
            .setSnapshotId("snapshot").setRequestId("request");
    ChatDiscussionCaptureOriginsTest() {
        when(dispatches.findDispatch("t","c","dispatch")).thenReturn(List.of(row));
        when(turns.findTurn("t","owner","c","turn")).thenReturn(turn);
        when(turns.findRequest("t","owner","c","request")).thenReturn(new ChatRequestEntity().setRequestDigest("sha256:"+h));
        when(members.enrolled(owner,"task","turn","dispatch",h,cap)).thenReturn(true);freeze();
    }
    void freeze() {
        var vector=Map.of("original","source");String sha=ChatDeliberationService.digest(Map.of("sourceVector",vector,"facts",facts));
        payload.put("factsManifest",facts);payload.put("sourceVector",vector);payload.put("contextHash",sha);
        turn.setContextDigest(sha);row.setPayloadJson(json.writeValueAsString(payload));
    }
    TaskDiscussionCaptureOrigin.Original read(){return service.find(owner,"task","agent","turn","dispatch",cap);}
    @Test void readsOriginalFrozenConfigurationAndMemberWithoutCurrentRegistrationOrLiveGrant() {
        var result=read();assertNotNull(result);assertEquals(config,result.configuration());assertEquals(turn.getContextDigest().substring(7),result.snapshotSha256());
        verify(members).enrolled(owner,"task","turn","dispatch",h,cap);
        verify(dispatches).findDispatch("t","c","dispatch");verifyNoMoreInteractions(dispatches);
        facts.remove("discussionCostConfiguration");freeze();assertNull(read());
    }
    @Test void rejectsForeignOwnerAgentTaskRunAndUnenrolledOrReplacedContext() {
        row.setOwnerJiacn("foreign");assertNull(read());row.setOwnerJiacn("owner");
        payload.put("taskId","foreign");freeze();assertNull(read());payload.put("taskId","task");freeze();
        turn.setTargetAgentId("other");assertNull(read());turn.setTargetAgentId("agent");
        turn.setDispatchId("replacement");assertNull(read());turn.setDispatchId("dispatch");
        when(members.enrolled(owner,"task","turn","dispatch",h,cap)).thenReturn(false);assertNull(read());
        when(members.enrolled(owner,"task","turn","dispatch",h,cap)).thenReturn(true);
        turn.setContextDigest("sha256:"+h);assertNull(read());
    }
    @Test void corruptedOriginalAndUnknownPolicyAreNotMissingOrZeroCost() {
        facts.put("discussionCostConfiguration",Map.of("unknown","policy"));freeze();assertThrows(IllegalArgumentException.class,this::read);
        facts.put("discussionCostConfiguration",config.canonical());freeze();
        payload.put("factsManifest",Map.of("participantAgentIds",List.of("agent"),"taskUsageCapture",facts.get("taskUsageCapture")));
        row.setPayloadJson(json.writeValueAsString(payload));assertThrows(IllegalStateException.class,this::read);
    }
    @Test void measuredPlanIntakeRequiresTheOriginalSnapshotAndConfiguration() {
        var access=new ChatDiscussionCaptureAccess(mock(AuthenticatedRuntimeOperation.class),
                mock(ChatUsageDispatchAuthority.class),members);
        access.setOrigins(service);
        var binding=new cn.jia.economy.usage.UsageCaptureJournal.Binding("t","c","owner","agent","task","turn","dispatch",cap);
        String snapshot=turn.getContextDigest().substring(7);
        var plan=new HashMap<String,Object>(Map.of("snapshotSha256",snapshot,"coveragePolicyVersion","TASK_DISCUSSION_TEXT_V1",
                "costConfiguration",config.canonical(),"dispatchGroup",Map.of()));
        assertTrue(access.matchesPlan(binding,snapshot,plan));
        assertFalse(access.matchesPlan(binding,h,plan));
        var changed=new HashMap<>(config.canonical());changed.put("toolPolicyVersion","c".repeat(64));
        plan.put("costConfiguration",changed);assertFalse(access.matchesPlan(binding,snapshot,plan));
        plan.put("costConfiguration",config.canonical());
        when(members.enrolled(owner,"task","turn","dispatch",h,cap)).thenReturn(false);
        assertFalse(access.matchesPlan(binding,snapshot,plan));
    }
    @Test void legacyPlanStillRecordsObservationsButCannotClaimMeasuredPolicyWithoutOriginal() {
        var access=new ChatDiscussionCaptureAccess(mock(AuthenticatedRuntimeOperation.class),
                mock(ChatUsageDispatchAuthority.class),members);
        var binding=new cn.jia.economy.usage.UsageCaptureJournal.Binding("t","c","owner","agent","task","turn","dispatch",cap);
        var plan=new HashMap<String,Object>(Map.of("snapshotSha256",h,"coveragePolicyVersion","CHAT_SOURCE_UNVERIFIED_V1"));
        assertTrue(access.matchesPlan(binding,h,plan));
        plan.put("dispatchGroup",Map.of());assertFalse(access.matchesPlan(binding,h,plan));
        plan.put("coveragePolicyVersion","TASK_DISCUSSION_TEXT_V1");plan.put("costConfiguration",config.canonical());
        assertFalse(access.matchesPlan(binding,h,plan));
        plan.put("coveragePolicyVersion","UNKNOWN");assertFalse(access.matchesPlan(binding,h,plan));
    }

}
