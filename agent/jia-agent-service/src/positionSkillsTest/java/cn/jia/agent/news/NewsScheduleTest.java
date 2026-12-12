package cn.jia.agent.news;

import cn.jia.agent.api.MySchedulesController;
import cn.jia.agent.mapper.NewsScheduleMapper;
import cn.jia.agent.mapper.NewsScheduleMapper.*;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.*;
import cn.jia.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class NewsScheduleTest {
    final NewsScheduleMapper rows=mock(NewsScheduleMapper.class);
    final ScheduleService scheduler=mock(ScheduleService.class);
    final NewsGateway gateway=mock(NewsGateway.class);
    final TaskService plans=mock(TaskService.class);
    final FixedTenantAdmissionPolicy scope=new FixedTenantAdmissionPolicy("t","c");
    final NewsSchedules service=new NewsSchedules(rows,scheduler,plans,scope,gateway);
    final OwnerScope owner=new OwnerScope("t","c","me");
    final String id="4a4e4a5d-8cfc-44b9-a293-321cf3b9bfab";
    final Fields fields=new Fields("气候大会","DAILY","2099-12-31","WECHAT","news_friend");
    final ScheduleKey key=NewsSchedules.key(owner,id);

    @Test void wireAndOwnership() throws Exception {
        when(rows.linchong("t","c","me","a")).thenReturn(null);
        var mvc=MockMvcBuilders.standaloneSetup(new MySchedulesController(service)).build();
        var jwt=Jwt.withTokenValue("fixture").header("alg","none").claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        var auth=new JwtAuthenticationToken(jwt,List.of());
        String json="""
            {"protocolVersion":1,"requestId":"subscribe","data":{"id":"4a4e4a5d-8cfc-44b9-a293-321cf3b9bfab","agentId":"a",
            "fields":{"topic":"气候大会","period":"DAILY","endDate":"2099-12-31","channel":"WECHAT","account":"news_friend"}}}
            """;
        var req=post("/agent/my-schedules/news").contentType("application/json").characterEncoding("UTF-8").content(json);
        mvc.perform(req).andExpect(status().isUnauthorized());
        mvc.perform(req.principal(auth)).andExpect(status().isForbidden());
        verifyNoInteractions(scheduler);
        when(rows.linchong("t","c","me","a")).thenReturn(1L);
        when(rows.insert(eq(owner),eq(id),eq("a"),anyString(),eq(fields),anyLong(),anyLong())).thenAnswer(call->{
            when(rows.receipt(owner,id)).thenReturn(new Receipt(call.getArgument(3),"ACTIVE")); return 1;
        });
        mvc.perform(req).andExpect(status().isOk());
        mvc.perform(req).andExpect(status().isOk());
        verify(scheduler).reschedule(eq(key),anyLong());
        mvc.perform(req.content(json.replace("news_friend","other"))).andExpect(status().isConflict());
    }
    @Test void dateBoundaries() {
        long now=Instant.parse("2026-12-12T01:00:00Z").toEpochMilli();
        assertEquals(Instant.parse("2026-12-14T01:00:00Z").toEpochMilli(),NewsSchedules.next("WEEKLY",now));
        assertEquals(Instant.parse("2027-01-01T01:00:00Z").toEpochMilli(),NewsSchedules.next("MONTHLY",now));
        var today=new Fields("x","DAILY","2026-12-12","EMAIL","a@example.org");
        assertEquals(now,NewsSchedules.validate(today,now-1));
        assertThrows(PositionSkillException.class,()->NewsSchedules.validate(today,now));
        assertThrows(PositionSkillException.class,()->NewsSchedules.validate(new Fields("x","WEEKLY","2099-01-01","SMS","email"),now));
    }
    @Test void otherOwnerOrStaleRevisionCannotCancel() {
        when(rows.lockReminder(owner,1)).thenReturn(null);
        assertThrows(PositionSkillException.class,()->service.cancelReminder(owner,1));
        assertThrows(PositionSkillException.class,()->service.change(owner,id,1,"delete",null));
        when(rows.lock(owner,id)).thenReturn(new Item(id,2,"x","DAILY","2099-12-31","SMS","123456789","ACTIVE",1L,null,null));
        assertThrows(PositionSkillException.class,()->service.change(owner,id,1,"pause",null));
        verifyNoInteractions(plans,scheduler);
        when(rows.change(eq(owner),eq(id),eq(2L),eq("PAUSED"),isNull(),any())).thenReturn(1);
        service.change(owner,id,2,"pause",null);
        verify(scheduler).cancel(key);
    }
    @Test void occurrenceAdvancesBeforeProviderAndLeaseReplayIsInert() {
        var manager=mock(PlatformTransactionManager.class);
        var job=new NewsScheduleJob(rows,scheduler,scope,manager,gateway);
        var input=new ScheduledInvocation("t",key,1);
        var due=new Dispatch("me","a","x","DAILY","2099-01-01","EMAIL","a@example.org",1L);
        when(rows.due(eq("t"),eq("c"),eq(id),anyLong())).thenReturn(due).thenReturn(null);
        when(rows.linchong("t","c","me","a")).thenReturn(1L);
        when(rows.advance(eq(owner),eq(id),eq(1L),anyLong(),eq("ACTIVE"),eq("PENDING"))).thenReturn(1);
        when(gateway.deliver(owner,id,due)).thenReturn("UNKNOWN");
        job.executeScheduled(input); job.executeScheduled(input);
        var order=inOrder(scheduler,manager,gateway,rows);
        order.verify(scheduler).reschedule(eq(key),anyLong());
        order.verify(manager).commit(any());
        order.verify(gateway).deliver(owner,id,due);
        order.verify(rows).finish(owner,id,1,"UNKNOWN");
        verify(gateway,times(1)).deliver(owner,id,due);
    }
}
