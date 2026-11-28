package cn.jia.agent.service;

import cn.jia.agent.skill.quote.CostConfigurationObservation;

/** Original CHAT admission only. Implemented by Chat; Agent never reads Chat tables or current registration.
 * Internal associated capture lookup, not HTTP access or permission to execute. */
public interface TaskDiscussionCaptureOrigin {
    record Original(String snapshotSha256,CostConfigurationObservation configuration) {
        public Original {
            if(snapshotSha256==null||!snapshotSha256.matches("[0-9a-f]{64}")||configuration==null
                    ||!"TASK_DISCUSSION_TEXT_V1".equals(configuration.capturePolicyVersion())
                    ||configuration.routeRefs().size()!=1||!"MODEL_RESPONSE".equals(configuration.routeRefs().getFirst().kind())
                    ||!"INFERENCE".equals(configuration.routeRefs().getFirst().component()))throw new IllegalArgumentException("Invalid original discussion policy");
        }
    }
    Original find(AgentTaskExecutionGrantService.Scope owner,String taskId,String agentId,String turnId,String dispatchId,String captureId);
}
