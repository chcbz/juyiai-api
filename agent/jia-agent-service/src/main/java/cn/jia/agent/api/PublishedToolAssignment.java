package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.service.*;
import cn.jia.economy.task.TaskBillingService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import static cn.jia.agent.position.PositionSkillException.require;

/** Internal only. Called by the publication consumer inside its owner/idempotency transaction.
 * No provider call, provider keys, HTTP price, or synthetic charge. */
@Service
public class PublishedToolAssignment {
    record Terms(String publicationSha,String agentId,NativeTaskPreparation.Instruction instruction,
                 String mime,long priceWen,java.util.Map<String,String> program,
                 List<AgentTaskCreationOperationService.InputReference> inputOrder) {}
    private final AgentExternalServicePolicyService policies;
    private final AgentTaskMutationTransaction roots;
    private final AgentTaskRequirementSnapshotService requirements;
    private final NativeTaskPreparation preparation;
    private final AgentTaskExecutionGrantService grants;
    private final TaskBillingService billing;
    public PublishedToolAssignment(AgentExternalServicePolicyService policies,AgentTaskMutationTransaction roots,
            AgentTaskRequirementSnapshotService requirements,NativeTaskPreparation preparation,
            AgentTaskExecutionGrantService grants,TaskBillingService billing){
        this.policies=policies;this.roots=roots;this.requirements=requirements;this.preparation=preparation;
        this.grants=grants;this.billing=billing;
    }
    @Transactional(propagation=Propagation.MANDATORY,rollbackFor=Exception.class)
    public void assign(Actor actor,String task,String requestKey,Terms terms){
        var scope=new AgentTaskExecutionGrantService.Scope(actor.tenantId(),actor.clientId(),actor.ownerJiacn());
        roots.executeWithLockedTaskRootInOwnerScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),task,root->{
            require("open".equals(root.getRewardStatus()),409,"TOOL_TASK_ALREADY_ASSIGNED");
            var targets=policies.quoteTargets(scope,task,List.of(terms.agentId()),true);
            require(targets.size()==1 && terms.agentId().equals(targets.getFirst().agent()),409,"EXECUTOR_NO_LONGER_ELIGIBLE");
            var requirement=requirements.readCurrentWithinLockedTask(scope,task,root);
            var inputs=grants.snapshotTaskInputsWithinLockedTask(scope,task);
            var binding=new NativeTaskPreparation.Binding(scope,task,root.getTaskVersion(),requirement.requirementRevision(),requirement.sha256(),inputs.digest(),targets.getFirst());
            var output=new NativeTaskPreparation.Output(NativeTaskPreparation.Mode.ARTIFACTS,List.of(terms.mime()));
            // freeze revalidates the exact installed instruction against the candidate's current citable options.
            var intent=preparation.freeze(new NativeTaskPreparation.Intent(NativeTaskPreparation.INSTRUCTION,binding,output,terms.instruction(),terms.program(),terms.inputOrder()));
            var target=targets.getFirst();
            var quoteBinding=new TaskBillingService.Binding(binding.requirementRevision(),binding.requirementSha(),binding.inputSha(),terms.agentId(),requestKey,
                    TaskBillingService.Binding.executorDigest(target.provider(),target.binding(),target.externalPolicyRevision()));
            var write=new TaskBillingService.PublishedOfferWrite(quoteBinding,terms.publicationSha(),terms.priceWen(),intent.sha256());
            var quote=billing.storeOffersBatch(new TaskBillingService.Task(actor.scope(),actor.ownerJiacn(),task),actor.actorId(),List.of(write)).getFirst();
            grants.assignForDeliberation(scope,task,requestKey,terms.agentId(),binding.taskVersion(),binding.requirementRevision(),
                    new AgentTaskExecutionGrantService.Payment(actor.actorId(),quote.quoteId(),requestKey));
            return null;
        });
    }
}
