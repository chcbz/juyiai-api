package cn.jia.agent.service.usage;

import cn.jia.economy.pricing.MeasuredTaskRepricing;
import cn.jia.economy.pricing.ModelTokenPrice;
import cn.jia.economy.usage.ConfirmedSampleEvidence;
import java.util.EnumMap;
import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Source adapter for already-associated normalized responses. Unknown actual invoice identity does not erase quantities. */
@Component
public final class NativeSampleResponseDecoder implements ConfirmedSampleEvidence.Decoder {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final cn.jia.economy.usage.UsageCostService costs;
    private final cn.jia.agent.dao.PersonalWorkspaceExecutionDao admissions;
    private final cn.jia.agent.dao.SkillExecutionDao skills;
    public NativeSampleResponseDecoder(cn.jia.economy.usage.UsageCostService costs,cn.jia.agent.dao.PersonalWorkspaceExecutionDao admissions,cn.jia.agent.dao.SkillExecutionDao skills){
        this.costs=java.util.Objects.requireNonNull(costs);this.admissions=java.util.Objects.requireNonNull(admissions);this.skills=java.util.Objects.requireNonNull(skills);
    }
    private cn.jia.agent.service.TaskDiscussionCaptureOrigin discussions;
    @org.springframework.beans.factory.annotation.Autowired
    public void setDiscussions(cn.jia.agent.service.TaskDiscussionCaptureOrigin value){discussions=java.util.Objects.requireNonNull(value);}
    @Override public ConfirmedSampleEvidence.ScopedFold openScoped(cn.jia.economy.task.TaskBillingService.Task task,ConfirmedSampleEvidence.ScopedExecution execution){
        var nativeSource=NativeScopedSampleCapture.open(task,execution,costs,admissions,skills,this);
        if(nativeSource!=null || discussions==null)return nativeSource;
        if(!NativeCaptureEvidence.captureIdentity(execution.execution(),execution.run()).equals(execution.captureId()))return null;
        var original=discussions.find(new cn.jia.agent.service.AgentTaskExecutionGrantService.Scope(task.scope().tenantId(),task.scope().clientId(),task.ownerJiacn()),
                task.taskId(),execution.agent(),execution.execution(),execution.run(),execution.captureId());
        return original==null?null:new DiscussionScopedSampleCapture(execution,original,this);
    }
    @Override public MeasuredTaskRepricing.Fact decodeChild(cn.jia.economy.task.TaskBillingService.Task task,ConfirmedSampleEvidence.Response close){return NativeImageSampleOperation.read(costs,task,close);}
    // Never infer zero tools merely because every MODEL response had measured tokens.
    @Override public boolean coversAllOperations(String groupVersion,String policy){
        return "NATIVE_DISPATCH_GROUP_V1".equals(groupVersion)&&("TEXT_MODEL_ONLY_V1".equals(policy)||NativeCaptureCoverage.LOCAL_POLICY.equals(policy)||"NATIVE_PINNED_IMAGE_V1".equals(policy));
    }
    @Override public MeasuredTaskRepricing.Fact decode(ConfirmedSampleEvidence.Response row){
        var e=JSON.readTree(row.evidenceJson());var o=e.path("observation");String attempt=o.path("sourceAttemptId").asText();
        if(!"RESPONSE".equals(e.path("kind").asText())||!row.captureId().equals(e.path("captureId").asText())
                ||!row.sourceRevision().equals(e.path("sourceRevision").asText())||!row.recordId().equals(e.path("recordId").asText())
                ||!row.recordId().equals(NativeCaptureEvidence.digest(List.of("USAGE_RECORD_V2",row.captureId(),"RESPONSE",List.of(attempt)))))
            throw new IllegalStateException("Wrong measured response head");
        var q=o.path("measuredQuantities");String basis=q.path("normalizationBasis").asText();
        if(!"RESPONSES_TEXT_TOKENS_V1".equals(basis)||!"COMPLETE".equals(q.path("coverage").asText())||!q.path("tokens").isObject())return null;
        var counts=new EnumMap<ModelTokenPrice.Category,Long>(ModelTokenPrice.Category.class);
        for(var entry:q.get("tokens").properties())counts.put(ModelTokenPrice.Category.valueOf(entry.getKey()),Long.parseLong(entry.getValue().asText()));
        return new MeasuredTaskRepricing.Fact(new MeasuredTaskRepricing.Operation("NATIVE_RESPONSE_USAGE",attempt),"MODEL_RESPONSE","INFERENCE",row.evidenceSha(),new MeasuredTaskRepricing.Tokens(basis,counts));
    }
}
