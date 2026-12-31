package cn.jia.agent.service;

/** Security boundary for explicit requirement confirmation; does not grant task access. */
public interface AgentTaskRequirementConfirmationActor {
    AgentTaskExecutionGrantService.Scope authenticatedOwner();
}
