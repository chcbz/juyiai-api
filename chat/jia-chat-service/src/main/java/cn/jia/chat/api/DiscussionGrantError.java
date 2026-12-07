package cn.jia.chat.api;

import cn.jia.agent.service.AgentTaskExecutionGrantException;
import cn.jia.core.entity.JsonResult;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;

final class DiscussionGrantError {
    private DiscussionGrantError() { }
    static ResponseEntity<JsonResult<Void>> response(AgentTaskExecutionGrantException error) {
        String message = error.reason() == AgentTaskExecutionGrantException.Reason.GRANT_REVOKED
                ? "该 Agent 的事项授权已撤销，无法继续办理。" : "事项办理上下文不可用。";
        return ResponseEntity.status(error.status()).cacheControl(CacheControl.noStore())
                .body(JsonResult.failure(error.code(), message));
    }
}
