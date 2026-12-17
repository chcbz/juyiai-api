package cn.jia.agent.entity;

/** Local post-commit wake target only. No command, credential or installation evidence. */
public record MessageWorkAvailable(String tenantId,String clientId,String ownerJiacn,String agentId) {}
