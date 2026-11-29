package cn.jia.chat.service.usage;

import cn.jia.agent.service.AuthenticatedRuntimeOperation;
import cn.jia.agent.service.TaskDiscussionCaptureLookup;
import cn.jia.economy.usage.UsageCaptureJournal.Binding;
import java.security.Principal;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/** A binding never enters through the wire. POST and read-back use this same fence. */
@Service
public final class ChatDiscussionCaptureAccess {
    private final AuthenticatedRuntimeOperation auth;
    private final ChatUsageDispatchAuthority dispatches;
    private final TaskDiscussionCaptureLookup members;
    public ChatDiscussionCaptureAccess(AuthenticatedRuntimeOperation auth,ChatUsageDispatchAuthority dispatches,TaskDiscussionCaptureLookup members){
        this.auth=auth;this.dispatches=dispatches;this.members=members;
    }
    private cn.jia.agent.service.TaskDiscussionCaptureOrigin origins;
    @org.springframework.beans.factory.annotation.Autowired
    public void setOrigins(cn.jia.agent.service.TaskDiscussionCaptureOrigin value) {
        origins=java.util.Objects.requireNonNull(value);
    }
    /** Called inside the device fence. Intake is not proof of complete usage: the existing
     * projection still checks the entire closed source set against these original facts. */
    public boolean matchesPlan(Binding binding,String snapshot,java.util.Map<?,?> observation) {
        if (!java.util.Objects.equals(snapshot,observation.get("snapshotSha256"))) return false;
        if ("CHAT_SOURCE_UNVERIFIED_V1".equals(observation.get("coveragePolicyVersion")))
            return !observation.containsKey("dispatchGroup"); // Historical observations remain incomplete.
        if (!"TASK_DISCUSSION_TEXT_V1".equals(observation.get("coveragePolicyVersion")) || origins==null
                || !(observation.get("costConfiguration") instanceof java.util.Map<?,?> configuration)) return false;
        var original=origins.find(new cn.jia.agent.service.AgentTaskExecutionGrantService.Scope(
                binding.tenantId(),binding.clientId(),binding.ownerJiacn()),binding.taskId(),binding.agentId(),
                binding.executionId(),binding.runId(),binding.captureId());
        return original!=null && snapshot.equals(original.snapshotSha256())
                && original.configuration().equals(cn.jia.agent.skill.quote.CostConfigurationObservation.fromCanonical(configuration));
    }
    public <T> T withCapture(Principal principal,String turn,String dispatch,String contextHash,String capture,Function<Binding,T> operation){
        return auth.withAuthenticatedDevice(principal,device->operation.apply(dispatches.capture(device,turn,dispatch,contextHash,capture,members)));
    }
}
