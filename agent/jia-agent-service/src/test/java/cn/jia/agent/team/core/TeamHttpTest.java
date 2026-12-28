package cn.jia.agent.team.core;

import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.api.TeamTaskController;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.team.TeamScope;
import cn.jia.core.entity.JsonResult;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TeamHttpTest {
    private final TeamTasks tasks=mock(TeamTasks.class);
    private final TeamTaskController http=new TeamTaskController(tasks,mock(TeamOperations.class),new FixedTenantAdmissionPolicy("0","web"));
    private static JwtAuthenticationToken jwt(String client) {
        var jwt=Jwt.withTokenValue("fixture").header("alg","none").claim("tenant_id","0").claim("client_id",client)
                .claim("jiacn","owner").subject("payer").build();
        return new JwtAuthenticationToken(jwt,List.of(),"not-the-payer");
    }
    private static MockHttpServletRequest request(String method) {
        var req=new MockHttpServletRequest(method,"/agent/tasks/task/team");
        req.addHeader("Team-Protocol","team-2"); req.addHeader("Idempotency-Key","team-request-0001");
        req.setContentType("application/json"); return req;
    }
    @Test void optionsAuthenticateOwnerAndPayerSeparatelyAndNeverCache() {
        var s=new TeamScope("0","web","owner","task");
        when(tasks.options(s,"payer")).thenReturn(Map.of("schema","team-2","taskId","task","activePlan",false));
        var result=http.options("task",jwt("web"),request("GET"));
        verify(tasks).options(s,"payer");
        assertEquals("private, no-store",result.getHeaders().getFirst("Cache-Control"));
        assertEquals("E0",((JsonResult<?>)result.getBody()).getCode());
    }
    @Test void legacyHeaderDuplicateHeaderWrongPartitionAndHiddenQueryNeverReachApplication() {
        var req=request("GET");
        assertThrows(TeamFailure.class,()->http.snapshot("task",jwt("other"),req));
        req.addHeader("Team-Protocol","team-2");
        assertThrows(TeamFailure.class,()->http.snapshot("task",jwt("web"),req));
        req.removeHeader("Team-Protocol");
        assertEquals("TEAM_CAPABILITY_REQUIRED",assertThrows(TeamFailure.class,()->http.snapshot("task",jwt("web"),req)).code());
        req.addHeader("Team-Protocol","team-2"); req.setQueryString("owner=provider");
        assertThrows(TeamFailure.class,()->http.snapshot("task",jwt("web"),req));
        verifyNoInteractions(tasks);
    }
    @Test void rawCommandOrAmbiguousEnvelopeFailsBeforeIdempotency() {
        for (var bad:List.of("{}","{\"protocolVersion\":1,\"requestId\":\"r\",\"data\":{\"a\":1,\"a\":1}}",
                "{\"protocolVersion\":1,\"requestId\":\"r\",\"data\":{\"foo\":null}}")) {
            var req=request("POST"); req.setContent(bad.getBytes(StandardCharsets.UTF_8));
            var failure=assertThrows(TeamFailure.class,()->http.post("task","previews",jwt("web"),req));
            assertEquals(400,http.failure(failure).getStatusCode().value());
        }
        verifyNoInteractions(tasks);
    }
}
