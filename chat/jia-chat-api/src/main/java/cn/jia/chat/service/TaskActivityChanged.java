package cn.jia.chat.service;

/** Read-side invalidation only. Never authorizes execution, downloads or settlement. */
public record TaskActivityChanged(String tenantId,String clientId,String ownerJiacn,String taskId) {
    public record PublicReply(String tenant,String client,String owner,String conversation,String request) {}
}
