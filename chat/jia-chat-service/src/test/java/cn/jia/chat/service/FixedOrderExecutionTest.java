package cn.jia.chat.service;

import cn.jia.agent.entity.AgentTaskBountyBootstrapClaimDTO;
import cn.jia.agent.service.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FixedOrderExecutionTest {
    @Test void restoreFrozenSequenceWithoutChangingAuthorizedSet(){
        var a=new AgentTaskBountyBootstrapClaimDTO.ReferenceSummary("a",1,"INPUT","image/png",1,sha);
        var b=new AgentTaskBountyBootstrapClaimDTO.ReferenceSummary("b",2,"INPUT","image/png",1,sha);
        var first=new AgentTaskCreationOperationService.InputReference("a",1,"INPUT");
        var second=new AgentTaskCreationOperationService.InputReference("b",2,"INPUT");
        var stale=new AgentTaskCreationOperationService.InputReference("b",1,"INPUT");
        var refs=List.of(a,b);
        assertSame(refs,FixedOrderExecution.ordered(refs,null));
        assertEquals(List.of(b,a),FixedOrderExecution.ordered(refs,List.of(second,first)));
        for(var bad:List.of(List.of(first),List.of(first,first),List.of(first,stale)))
            assertThrows(IllegalStateException.class,()->FixedOrderExecution.ordered(refs,bad));
    }
    @Test void projectionAndRecoveryCannotBypassReviewLease(){
        var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var flow=new ToolOrderAutoAcceptance(db,null,null,null,null,null);
        var hint=new ChatBountyAssetProjector.TaskProjectionCommitted("t","c","owner","task");
        flow.onProjection(hint);
        verify(db).query(startsWith(ToolOrderAutoAcceptance.READY),any(org.springframework.jdbc.core.RowMapper.class),
                anyLong(),eq("t"),eq("c"),eq("owner"),eq("task"));
        flow.review(List.of(new ToolOrderAutoAcceptance.Order("key","task","t","c","owner",null)),100L);
        verify(db).update(contains("next_review_at<=?"),eq(5100L),eq("key"),eq(100L));
        verifyNoMoreInteractions(db);
    }
    @org.junit.jupiter.api.Test void acceptanceMatchesOriginalResultNotManifestOrSibling(){
        var source=new ToolOrderAutoAcceptance.Source("req","step","conv",1,"out","hash","execution","agent");
        var result=new ChatTaskDeliveryReviewReadService.Item("a","1","hash","RESULT","RESULT",java.util.Map.of("kind","CONVERSATION_OUTPUT","requestId","req","stepId","step","outputId","out"),null);
        var manifest=new ChatTaskDeliveryReviewReadService.Item("m","1","manifesthash","manifest","MANIFEST",null,null);
        var batch=new ChatTaskDeliveryReviewReadService.Batch("d","1","SUBMITTED","digest","",1,java.util.List.of(manifest,result),java.util.List.of("ACCEPT"));
        org.junit.jupiter.api.Assertions.assertTrue(ToolOrderAutoAcceptance.orderedResult(batch,source));
        org.junit.jupiter.api.Assertions.assertFalse(ToolOrderAutoAcceptance.orderedResult(batch,new ToolOrderAutoAcceptance.Source("req","step","conv",1,"other","hash","execution","agent")));
    }

    @Test void onlyAnExplicitOrderActionCanRunBeforeSubmission(){
        var actions=mock(TaskResultActionService.class);
        var flow=new ToolOrderAutoAcceptance(null,null,null,null,null,actions);
        var original=new ToolOrderAutoAcceptance.Source("req","step","conv",1,"out","hash","execution","agent");
        assertTrue(flow.executeResult(new ToolOrderAutoAcceptance.Order("key","task","t","c","me",null),original));
        verifyNoInteractions(actions);
        var order=new ToolOrderAutoAcceptance.Order("key","task","t","c","me","snapshot");
        var actor=new PersonalWorkspaceExecutionService.OwnerScope("t","c","me");
        var artifact=new TaskResultActionService.Artifact("task","execution","conv","agent","out","hash");
        when(actions.execute(actor,"key","snapshot",artifact)).thenReturn(false,true);
        assertFalse(flow.executeResult(order,original));
        assertTrue(flow.executeResult(order,original));
    }

    final AgentTaskExecutionGrantService.Scope owner=new AgentTaskExecutionGrantService.Scope("0","client","owner");
    final FixedOrderInitialAction orders=mock(FixedOrderInitialAction.class);
    final AgentTaskExecutionGrantService grants=mock(AgentTaskExecutionGrantService.class);
    final SkillExecutionService executions=mock(SkillExecutionService.class);
    final FixedOrderExecution service=new FixedOrderExecution(orders,grants,executions);
    final String sha="a".repeat(64), key="ASSIGN_AND_START:fixed-tool-"+sha;
    final AgentTaskBountyBootstrapClaimDTO claim=new AgentTaskBountyBootstrapClaimDTO("boot","0","client","owner","task",key,1,"TASK_REQUIREMENT_REVISION_V1",2,"agent","grant",1,"DELIBERATE",List.of(),sha,"worker",1,1,1);
    final ChatBountyConversationService.Discussion conversation=new ChatBountyConversationService.Discussion("42",1,false);
    void prepare(){
        var binding=new NativeTaskPreparation.Binding(owner,"task",1,1,sha,sha,new AgentExternalServicePolicyService.QuoteTarget("agent","owner",1,1));
        var pin=new NativeTaskPreparation.Instruction("install","example","1",sha,SkillExecutionService.NATIVE_SKILL_SCRIPT_POLICY);
        when(orders.requirePending(owner,"task","agent",key)).thenReturn(new NativeTaskPreparation.Intent(NativeTaskPreparation.INSTRUCTION,binding,new NativeTaskPreparation.Output(NativeTaskPreparation.Mode.ARTIFACTS,List.of("text/plain")),pin));
    }
    @Test void ordinaryDiscussionAndOlderOrdersNeverOptInByProse(){
        assertFalse(FixedOrderInitialAction.candidate("ASSIGN_AND_START:tool-"+sha));assertFalse(FixedOrderInitialAction.candidate("make an image"));assertTrue(FixedOrderInitialAction.candidate(key));
    }
    @Test void changedRequirementCannotStart(){prepare();assertThrows(IllegalStateException.class,()->service.start(owner,claim,conversation,"b".repeat(64),"text","action"));verifyNoInteractions(grants,executions);}
    @Test void missingOrderAuthorityCannotStart(){when(orders.requirePending(owner,"task","agent",key)).thenThrow(new IllegalStateException());assertThrows(IllegalStateException.class,()->service.start(owner,claim,conversation,sha,"text","action"));verifyNoInteractions(grants,executions);}
    @Test void passesExactRequestAndSkillToFormalExecution(){prepare();
        when(grants.resolveAndAdmit(owner,"task",2,"agent","EXECUTE_SKILL",false)).thenReturn(new AgentTaskExecutionGrantService.Admission("grant",1,2,"agent","EXECUTE_SKILL",false,List.of(),null,null));
        when(executions.create(any(),any())).thenAnswer(call->{SkillExecutionService.Create cmd=call.getArgument(1);var s=cmd.snapshot();assertFalse(s.containsKey("fixedProgram"));assertEquals("not a routing keyword",s.get("instruction"));assertEquals("action",cmd.actionEventId());assertEquals("example",((Map<?,?>)((Map<?,?>)((List<?>)s.get("skills")).getFirst()).get("skill")).get("key"));return new SkillExecutionService.Creation("exec","task","run","42","agent","QUEUED",ChatSkillSnapshotJson.sha(s));});
        assertEquals("exec",service.start(owner,claim,conversation,sha,"not a routing keyword","action").executionId());
    }
    @Test void programOnlyComesFromFrozenOrder(){
        prepare();var base=orders.requirePending(owner,"task","agent",key);
        var program=Map.of("mode","program","language","node","entry","main.mjs","source","process.stdout.write('x')","text","input");
        when(orders.requirePending(owner,"task","agent",key)).thenReturn(new NativeTaskPreparation.Intent(base.schema(),base.binding(),base.output(),base.instruction(),program));
        when(grants.resolveAndAdmit(owner,"task",2,"agent","EXECUTE_SKILL",false)).thenReturn(new AgentTaskExecutionGrantService.Admission("grant",1,2,"agent","EXECUTE_SKILL",false,List.of(),null,null));
        when(executions.create(any(),any())).thenAnswer(call->{SkillExecutionService.Create cmd=call.getArgument(1);
            assertEquals(program,cmd.snapshot().get("fixedProgram"));
            return new SkillExecutionService.Creation("exec","task","run","42","agent","QUEUED",ChatSkillSnapshotJson.sha(cmd.snapshot()));});
        assertEquals("exec",service.start(owner,claim,conversation,sha,"untrusted text","action").executionId());
    }
}
