package cn.jia.agent.team.core;

import cn.jia.agent.api.AgentTaskEventStreamController;
import cn.jia.agent.config.AgentTaskEventsGate;
import cn.jia.agent.config.AgentTaskEventsProperties;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.exception.AgentTaskWorkspaceException;
import cn.jia.agent.service.*;
import cn.jia.agent.service.AgentTaskEventBroker.TaskScope;
import cn.jia.agent.service.impl.team.core.TeamAuthority;
import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.service.impl.team.core.TeamEventService;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.core.util.JsonUtil;
import jakarta.servlet.AsyncEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TeamEventStreamTest {
    private static final TeamScope S = new TeamScope("0", "web", "owner", "task");
    private final TeamAccess access = mock(TeamAccess.class);
    private final AgentTaskEventAccessService legacy = mock(AgentTaskEventAccessService.class);
    private final AgentTaskEventReplayService replay = mock(AgentTaskEventReplayService.class);
    private final AgentTaskEventBroker broker = mock(AgentTaskEventBroker.class);
    private final TeamEventService events = new TeamEventService(access, broker, new FixedTenantAdmissionPolicy("0", "web"));
    private final Frozen frozen = mock(Frozen.class);
    private final Run run = mock(Run.class);
    private AgentTaskEventStreamController controller;
    private MockMvc mvc;

    @BeforeEach void setup() {
        when(access.marked(S)).thenReturn(true);
        when(frozen.payerUserId()).thenReturn("payer-secret");
        when(frozen.plan()).thenReturn(new TeamPlan("plan-1", "notice:1", 1,
                List.of(new TeamPlan.Participant("edit", "LEAD", "external-lead")), List.of(), List.of()));
        when(run.eventVersion()).thenReturn(7L);
        doAnswer(call -> {
            BiFunction<AgentTaskMetaEntity,Current,Object> read = call.getArgument(1);
            return read.apply(new AgentTaskMetaEntity(), new Current(S, run, frozen, List.of()));
        }).when(access).locked(eq(S), any());
        var gate = new AgentTaskEventsGate(new AgentTaskEventsProperties(true,
                List.of(new AgentTaskEventsProperties.AllowedScope("0", "web"))));
        controller = spy(new AgentTaskEventStreamController(legacy, replay, gate, events));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private static JwtAuthenticationToken jwt(String owner, String sub) {
        var jwt = Jwt.withTokenValue("fixture").header("alg", "none").claim("tenant_id", "0")
                .claim("client_id", "web").claim("jiacn", owner);
        if (sub != null) jwt.subject(sub);
        return new JwtAuthenticationToken(jwt.build(), List.of(), "payer-secret");
    }

    @Test void signedOwnerSeesOnlyRedactedCursorEvenWithExternalLead() throws Exception {
        when(broker.stream(any())).thenReturn(Flux.empty());
        var result = mvc.perform(get("/agent/tasks/task/events").principal(jwt("owner", "payer-secret"))
                        .accept(MediaType.TEXT_EVENT_STREAM).queryParam("actorAgentId", "external-lead")
                        .queryParam("sinceVersion", "0").header("Last-Event-ID", "task:task:6"))
                .andExpect(request().asyncStarted()).andExpect(header().string("Cache-Control", "private, no-store")).andReturn();
        String wire = mvc.perform(asyncDispatch(result)).andReturn().getResponse().getContentAsString();
        var data = wire.lines().filter(line -> line.startsWith("data:")).toList();
        assertEquals(1, data.size());
        var message = JsonUtil.getMapper().readValue(data.getFirst().substring(5), Map.class);
        assertEquals("task.event", message.get("messageType"));
        assertEquals("task:task:7", message.get("messageId"));
        assertEquals(Map.of("version", "7", "redacted", true), message.get("data"));
        assertFalse(wire.contains("external-lead") || wire.contains("payer-secret") || wire.contains("owner"));
        verifyNoInteractions(legacy, replay);
    }

    @Test void disconnectedAsyncDispatchLeavesCommittedStreamUntouchedAndCancelsSubscription() throws Exception {
        var cancelled = mock(Runnable.class);
        when(broker.stream(any())).thenReturn(Flux.<AgentTaskEventBroker.TaskEventWakeup>never().doOnCancel(cancelled));
        var initial = mvc.perform(get("/agent/tasks/task/events").principal(jwt("owner", "payer-secret"))
                        .accept(MediaType.TEXT_EVENT_STREAM).queryParam("actorAgentId", "external-lead")
                        .queryParam("sinceVersion", "7"))
                .andExpect(request().asyncStarted())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)).andReturn();
        initial.getResponse().flushBuffer();
        byte[] sent = initial.getResponse().getContentAsByteArray();
        var async = (MockAsyncContext) initial.getRequest().getAsyncContext();
        var error = new AsyncEvent(async, new AsyncRequestNotUsableException("client disconnected"));
        for (var listener : async.getListeners()) listener.onError(error);

        var result = mvc.perform(asyncDispatch(initial))
                .andExpect(status().isOk()).andExpect(content().bytes(sent)).andReturn();
        assertInstanceOf(AsyncRequestNotUsableException.class, result.getResolvedException());
        verify(controller).handleUnusableResponse(any());
        verify(controller, never()).handleUnexpected(any());
        verify(cancelled).run();
    }

    @Test void ordinaryIoFailureBeforeStreamingStillReturnsJson503() throws Exception {
        when(access.marked(S)).thenAnswer(call -> { throw new IOException("store unavailable"); });
        mvc.perform(get("/agent/tasks/task/events").principal(jwt("owner", "payer-secret"))
                        .accept(MediaType.TEXT_EVENT_STREAM).queryParam("actorAgentId", "external-lead"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(jsonPath("$.code").value("TASK_EVENTS_UNAVAILABLE"));
    }

    @Test void cannotBorrowPayerOrChooseAnotherActor() throws Exception {
        for (var principal : List.of(jwt("owner", "provider"), jwt("owner", null), jwt("owner", "payer-secret"))) {
            mvc.perform(get("/agent/tasks/task/events").principal(principal).accept(MediaType.TEXT_EVENT_STREAM)
                            .queryParam("actorAgentId", "payer-secret".equals(principal.getToken().getSubject()) ? "other" : "external-lead")
                            .queryParam("payerUserId", "payer-secret"))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TASK_EVENTS_NOT_FOUND"));
        }
        verifyNoInteractions(legacy, replay, broker);
    }

    @Test void wrongOwnerCannotUsePayerOrQueryToFindTeam() throws Exception {
        when(legacy.authorize("0", "web", "provider", "task", "external-lead"))
                .thenThrow(new AgentTaskWorkspaceException(AgentTaskWorkspaceException.Reason.NOT_FOUND_OR_FORBIDDEN));
        mvc.perform(get("/agent/tasks/task/events").principal(jwt("provider", "payer-secret"))
                        .accept(MediaType.TEXT_EVENT_STREAM).queryParam("actorAgentId", "external-lead")
                        .queryParam("ownerJiacn", "owner"))
                .andExpect(status().isNotFound());
        verify(access).marked(new TeamScope("0", "web", "provider", "task"));
        verify(access, never()).locked(any(), any());
        verifyNoInteractions(replay, broker);
    }

    @Test void unmarkedTaskKeepsLegacyAuthorizationAndReplayWithoutPayer() {
        when(access.marked(S)).thenReturn(false);
        var subject = new AgentTaskEventAccessService.AuthorizedSubject("0", "web", "owner", "task", "worker", "worker", "lead");
        var scope = new AgentTaskEventReplayService.TaskScope("0", "web", "owner", "task");
        when(legacy.authorize("0", "web", "owner", "task", "worker")).thenReturn(subject);
        when(replay.replay(scope, 3)).thenReturn(Flux.never());
        var request = new MockHttpServletRequest();
        request.addParameter("actorAgentId", "worker");
        request.addHeader("Last-Event-ID", "task:task:3");
        var response = controller.events("task", request, jwt("owner", null));
        response.getBody().complete();
        verify(replay).replay(scope, 3);
        verifyNoInteractions(broker);
    }

    @Test void caughtUpCursorDoesNotReplayAndPayerIsRecheckedAfterAdmission() {
        when(broker.stream(any())).thenReturn(Flux.empty());
        assertNull(events.stream(S, "payer-secret", "external-lead", 7).blockFirst(Duration.ofSeconds(3)));
        var pending = events.stream(S, "payer-secret", "external-lead", 7);
        when(frozen.payerUserId()).thenReturn("another-payer");
        when(run.eventVersion()).thenReturn(8L);
        assertThrows(TeamFailure.class, () -> pending.blockFirst(Duration.ofSeconds(3)));
    }

    @Test void committedWakeupReadsCurrentTeamHeadNotLegacyVersion() throws Exception {
        try (var live = new AgentTaskEventBroker()) {
            var service = new TeamEventService(access, live, new FixedTenantAdmissionPolicy("0", "web"));
            var values = new LinkedBlockingQueue<Long>();
            var subscription = service.stream(S, "payer-secret", "external-lead", 0)
                    .subscribe(values::add);
            try {
                assertEquals(Long.valueOf(7), values.poll(3, TimeUnit.SECONDS));
                when(run.eventVersion()).thenReturn(9L);
                live.publish(new TaskScope("0", "web", "owner", "task"), 98765L);
                assertEquals(Long.valueOf(9), values.poll(3, TimeUnit.SECONDS));
            } finally { subscription.dispose(); }
        }
    }

    @Test void advancePublishesOnlyAfterPhysicalCommitAndNeverOnRollback() {
        var manager = new DataSourceTransactionManager(new DriverManagerDataSource("jdbc:h2:mem:team_notify", "sa", ""));
        var tx = new TransactionTemplate(manager);
        var store = mock(TeamStore.class);
        var authority = new TeamAuthority(null, store, null, null, null, null, null, null, null);
        var next = mock(Run.class);
        when(next.eventVersion()).thenReturn(8L);
        try (var publisher = new AgentTaskEventAfterCommitPublisher(broker, manager)) {
            ReflectionTestUtils.setField(authority, "events", publisher);
            tx.executeWithoutResult(status -> {
                authority.advance(S, run, next, "QUESTION", "private-reference");
                status.setRollbackOnly();
            });
            verifyNoInteractions(broker);
            tx.executeWithoutResult(status -> {
                authority.advance(S, run, next, "QUESTION", "private-reference");
                verifyNoInteractions(broker);
            });
            verify(broker).publish(new TaskScope("0", "web", "owner", "task"), 8L);
        }
    }
}
