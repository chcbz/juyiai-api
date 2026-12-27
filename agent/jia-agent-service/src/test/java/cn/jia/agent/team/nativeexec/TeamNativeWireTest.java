package cn.jia.agent.service.impl.team.nativeexec;

import cn.jia.agent.security.AgentRuntimeAuthenticationFilter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TeamNativeWireTest {
    @Test void onlyNegotiatedRuntimeRoutes() {
        for (String suffix:List.of("context","admission","consume","receipt","consume/","debug","../lease")) {
            var request=new MockHttpServletRequest("POST","/internal/agent/executions/e/runs/r/team/"+suffix);
            assertTrue(AgentRuntimeAuthenticationFilter.selectsRuntimeCredentialLane(request));
            assertFalse(AgentRuntimeAuthenticationFilter.allowed(request));
            request.addHeader("Team-Protocol","team-node-1");
            assertEquals(List.of("context","admission","consume","receipt").contains(suffix),AgentRuntimeAuthenticationFilter.allowed(request));
            request.setQueryString("x=1");
            assertFalse(AgentRuntimeAuthenticationFilter.allowed(request));
        }
    }
    @Test void rejectsAliasHeaderSmugglingAndLegacyEffects() {
        String root="/internal/agent/executions/e/runs/r/";
        for (String suffix:List.of("team/consume","team/consume;v=1","team/Consume","team/%63onsume","team//consume",
                "team/consumes","team/consume/","resume","effects/a/start","usage","lease","inputs/a/content")) {
            var q=new MockHttpServletRequest("POST",root+suffix);
            q.addHeader("Team-Protocol","team-node-1");
            assertEquals(List.of("team/consume","lease","inputs/a/content").contains(suffix),AgentRuntimeAuthenticationFilter.allowed(q));
            q.addHeader("Team-Protocol","team-node-1"); assertFalse(AgentRuntimeAuthenticationFilter.allowed(q));
            q.removeHeader("Team-Protocol"); q.addHeader("Team-Protocol","Team-Node-1"); assertFalse(AgentRuntimeAuthenticationFilter.allowed(q));
            q.removeHeader("Team-Protocol"); q.addHeader("Team-Protocol","team-node-1"); q.setMethod("GET");
            assertFalse(AgentRuntimeAuthenticationFilter.allowed(q));
        }
        assertTrue(AgentRuntimeAuthenticationFilter.allowed(new MockHttpServletRequest("POST",root+"resume")));
        assertTrue(AgentRuntimeAuthenticationFilter.allowed(new MockHttpServletRequest("GET","/internal/agent/executions/commands")));
    }
}
