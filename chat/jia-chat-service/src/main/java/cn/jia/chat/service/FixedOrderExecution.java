package cn.jia.chat.service;

import cn.jia.agent.entity.AgentTaskBountyBootstrapClaimDTO;
import cn.jia.agent.entity.AgentTaskBountyBootstrapClaimDTO.ReferenceSummary;
import cn.jia.agent.service.AgentTaskCreationOperationService.InputReference;
import cn.jia.agent.service.FixedOrderInitialAction;
import cn.jia.agent.service.AgentTaskExecutionGrantService;
import cn.jia.agent.service.SkillExecutionService;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import cn.jia.chat.api.ChatTypedDeliberationWire;
import java.util.*;
import org.springframework.stereotype.Service;

/** A published order already chose one installation, its inputs and outputs. No synthetic CHAT turn. */
@Service
final class FixedOrderExecution {
    private final FixedOrderInitialAction orders;
    private final AgentTaskExecutionGrantService grants;
    private final SkillExecutionService executions;
    FixedOrderExecution(FixedOrderInitialAction orders,AgentTaskExecutionGrantService grants,SkillExecutionService executions){this.orders=orders;this.grants=grants;this.executions=executions;}
    // Grant inputs are canonical sets. The frozen order can permute them, never add or drop one.
    static List<ReferenceSummary> ordered(List<ReferenceSummary> granted,List<InputReference> order){
        if(order==null)return granted;
        if(order.size()!=granted.size())throw new IllegalStateException("Order inputs changed");
        var byVersion=new HashMap<InputReference,ReferenceSummary>();
        for(var r:granted)byVersion.put(new InputReference(r.fileId(),r.version(),r.purpose()),r);
        return order.stream().map(key->{
            var input=byVersion.remove(key);
            if(input==null)throw new IllegalStateException("Order input binding changed");
            return input;
        }).toList();
    }
    record Started(String executionId,String grantId,long grantVersion){}
    Started start(AgentTaskExecutionGrantService.Scope owner,AgentTaskBountyBootstrapClaimDTO c,ChatBountyConversationService.Discussion conversation,String requirementSha,String content,String action){
        var intent=orders.requirePending(owner,c.taskId(),c.targetAgentId(),c.sourceBusinessActionId());
        if(!requirementSha.equals(intent.binding().requirementSha()) || intent.binding().requirementRevision()!=c.requirementRevision())throw new IllegalStateException("Fixed order requirement changed");
        var grant=grants.resolveAndAdmit(owner,c.taskId(),c.assignmentRevision(),c.targetAgentId(),"EXECUTE_SKILL",false);
        if(!c.grantId().equals(grant.grantId()) || c.grantVersion()!=grant.grantVersion())throw new IllegalStateException("Fixed order grant changed");
        var scope=new SkillExecutionService.TaskScope(conversation.conversationId(),conversation.generation(),c.taskId(),grant.grantId(),grant.grantVersion(),c.assignmentRevision());
        var inputs=ordered(c.references(),intent.inputOrder()).stream().map(r->{var identity=ChatTypedDeliberationWire.selectorMap(new ChatTypedDeliberationWire.SourceSelector("TASK_LINKED_WORKSPACE_VERSION",r.fileId(),Integer.toString(r.version()),r.purpose(),null,null));
            return Map.<String,Object>of("inputRef","source_"+ChatSkillSnapshotJson.sha(identity).substring(0,40),"sourceKind","TASK_LINKED_WORKSPACE_VERSION","sourceIdentity",identity,"contentMimeType",r.contentMimeType(),"byteLength",Long.toString(r.byteLength()),"sha256",r.contentHash());}).toList();
        var snapshot=ChatActionExecutionService.nativeHandoff(scope,c.targetAgentId(),action,content,Map.of("outputMode",intent.output().mode().name()),inputs);
        snapshot.put("outputs",intent.output().commandOutputs());snapshot.put("toolPolicyRef",intent.instruction().policy());snapshot.put("skills",List.of(intent.instruction().selection()));
        // Server-side order commitment only. Never take a routing instruction from user parameters.
        if(intent.program()!=null){
            boolean direct="capability".equals(intent.program().get("mode"));
            if(direct && inputs.size()!=("file".equals(intent.program().get("input"))?1:0))throw new IllegalStateException("Direct order has unexpected inputs");
            snapshot.put(direct?"fixedCapability":"fixedProgram",intent.program());
        }
        var result=executions.create(new PersonalWorkspaceExecutionService.OwnerScope(owner.tenantId(),owner.clientId(),owner.ownerJiacn()),new SkillExecutionService.Create(action,scope,c.targetAgentId(),snapshot));
        if(!"QUEUED".equals(result.state())||!ChatSkillSnapshotJson.sha(snapshot).equals(result.snapshotDigest()))throw new IllegalStateException("Fixed order admission not confirmed");
        return new Started(result.executionId(),grant.grantId(),grant.grantVersion());
    }
}
