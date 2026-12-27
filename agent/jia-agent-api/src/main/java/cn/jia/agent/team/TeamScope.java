package cn.jia.agent.team;

import cn.jia.agent.service.AgentTaskExecutionGrantService;
import cn.jia.economy.service.EconomyScope;
import cn.jia.economy.task.TaskBillingService;

/** Trusted task namespace S, never an execution identity or a public request body. */
public record TeamScope(String tenantId, String clientId, String ownerJiacn, String taskId) {
    public TeamScope {
        if (!TeamPlan.id(tenantId) || !TeamPlan.id(clientId) || !TeamPlan.id(ownerJiacn) || !TeamPlan.id(taskId)
                || tenantId.length()>50 || clientId.length()>50 || ownerJiacn.length()>50 || "0".equals(ownerJiacn))
            throw new IllegalArgumentException("Invalid team scope");
    }
    public AgentTaskExecutionGrantService.Scope owner() {
        return new AgentTaskExecutionGrantService.Scope(tenantId,clientId,ownerJiacn);
    }
    public TaskBillingService.Task billing() {
        return new TaskBillingService.Task(new EconomyScope(tenantId,clientId),ownerJiacn,taskId);
    }
}
