package cn.jia.chat.api;
import cn.jia.agent.service.AgentTaskExecutionGrantException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class DiscussionGrantErrorTest {
    @Test void onlyOwnerScopedRevocationIsForbidden() {
        for(var reason : new AgentTaskExecutionGrantException.Reason[]{AgentTaskExecutionGrantException.Reason.GRANT_REVOKED, AgentTaskExecutionGrantException.Reason.NOT_FOUND, AgentTaskExecutionGrantException.Reason.UNAUTHENTICATED}) {
            var response=DiscussionGrantError.response(new AgentTaskExecutionGrantException(reason,"private detail"));
            assertEquals(reason.status(),response.getStatusCode().value());
            assertEquals(reason.code(),response.getBody().getCode());
            assertFalse(response.getBody().getMsg().contains("private detail"));
        }
    }
}
