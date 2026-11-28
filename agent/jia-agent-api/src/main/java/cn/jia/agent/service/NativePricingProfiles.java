package cn.jia.agent.service;

/** Private measured cost registration. Parsing/storage belong to Agent service, not this API port.
 * No per-task execution authority, provider prices, user text or credentials. */
public interface NativePricingProfiles {
    /** Requires the caller's current authenticated installation/session transaction. */
    void observe(String tenant,String client,String provider,String agent,
            AgentManagedSessionLookup.SessionFence fence,Object report);
    /** Caller already holds the task/grant target authority, before conversation locks.
     * Returns only one unambiguous registered discussion policy, never a quote or current price. */
    cn.jia.agent.skill.quote.CostConfigurationObservation discussionAtAssignment(TaskAssigneeAuthorityService.Target target);
}
