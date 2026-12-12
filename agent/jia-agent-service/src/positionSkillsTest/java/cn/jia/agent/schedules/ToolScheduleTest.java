package cn.jia.agent.schedules;

import cn.jia.agent.api.MySchedulesController;
import cn.jia.agent.api.PublishedToolOrders;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import static cn.jia.agent.position.PositionSkillService.hash;
import cn.jia.agent.mapper.ToolScheduleMapper;
import cn.jia.agent.mapper.ToolScheduleMapper.*;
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
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ToolScheduleTest {
    final ToolScheduleMapper rows=mock(ToolScheduleMapper.class);
    final ScheduleService scheduler=mock(ScheduleService.class);
    final ScheduleDelivery gateway=mock(ScheduleDelivery.class);
    final TaskService plans=mock(TaskService.class);
    final FixedTenantAdmissionPolicy scope=new FixedTenantAdmissionPolicy("t","c");
    final ScheduledOrders matters=mock(ScheduledOrders.class);
    final ToolSchedules service=new ToolSchedules(rows,scheduler,plans,scope,gateway,matters);
    final PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    final ToolScheduleJob job=new ToolScheduleJob(rows,scheduler,scope,manager,gateway,matters);
    final Pin pin=new Pin("payer","t_"+"x".repeat(22),"a".repeat(64),"linchong","国际消息订阅","关注内容","简报");
    final OwnerScope owner=new OwnerScope("t","c","me");
    final String id="4a4e4a5d-8cfc-44b9-a293-321cf3b9bfab";
    final Fields fields=new Fields("气候大会","DAILY","2099-12-31","WECHAT","news_friend");
    final ScheduleKey key=ToolSchedules.key(owner,id);

    @Test void wireAndOwnership() throws Exception {
        when(rows.persona("t","c","me","a")).thenReturn(null);
        var mvc=MockMvcBuilders.standaloneSetup(new MySchedulesController(service)).build();
        var jwt=Jwt.withTokenValue("fixture").header("alg","none").subject("payer").claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        var auth=new JwtAuthenticationToken(jwt,List.of());
        String json="""
            {"protocolVersion":1,"requestId":"subscribe","data":{"id":"4a4e4a5d-8cfc-44b9-a293-321cf3b9bfab","agentId":"a","autoConsent":true,
            "code":"%s","publicationSha":"%s","fields":{"input":"气候大会","period":"DAILY","endDate":"2099-12-31","channel":"WECHAT","account":"news_friend"}}}
            """.formatted(pin.code(),pin.sha());
        var req=post("/agent/my-schedules/subscriptions").contentType("application/json").characterEncoding("UTF-8").content(json);
        mvc.perform(req).andExpect(status().isUnauthorized());
        mvc.perform(req.principal(auth)).andExpect(status().isForbidden());
        mvc.perform(req.content(json.replace("true","false"))).andExpect(status().isBadRequest());
        req.content(json);
        verifyNoInteractions(scheduler);
        when(matters.pin(owner,"payer","linchong",pin.code(),pin.sha())).thenReturn(pin);
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(rows.insert(eq(owner),eq(id),eq("a"),anyString(),eq(fields),anyLong(),anyLong(),eq(pin))).thenAnswer(call->{
            when(rows.receipt(owner,id)).thenReturn(new Receipt(call.getArgument(3),"ACTIVE")); return 1;
        });
        mvc.perform(req).andExpect(status().isOk());
        mvc.perform(req).andExpect(status().isOk());
        verify(scheduler).reschedule(eq(key),anyLong());
        mvc.perform(req.content(json.replace("news_friend","other"))).andExpect(status().isConflict());
    }
    @Test void dateBoundaries() {
        long now=Instant.parse("2026-12-12T01:00:00Z").toEpochMilli();
        assertEquals(Instant.parse("2026-12-14T01:00:00Z").toEpochMilli(),ToolSchedules.next("WEEKLY",now));
        assertEquals(Instant.parse("2027-01-01T01:00:00Z").toEpochMilli(),ToolSchedules.next("MONTHLY",now));
        var today=new Fields("x","DAILY","2026-12-12","EMAIL","a@example.org");
        assertEquals(now,ToolSchedules.validate(today,now-1));
        assertThrows(PositionSkillException.class,()->ToolSchedules.validate(today,now));
        assertThrows(PositionSkillException.class,()->ToolSchedules.validate(new Fields("x","WEEKLY","2099-01-01","SMS","email"),now));
    }
    @Test void otherOwnerOrStaleRevisionCannotCancel() {
        when(rows.lockReminder(owner,1)).thenReturn(null);
        assertThrows(PositionSkillException.class,()->service.cancelReminder(owner,1));
        assertThrows(PositionSkillException.class,()->service.change(owner,"payer",id,1,"delete",null));
        when(rows.lock(owner,id)).thenReturn(new Item(id,2,"x","DAILY","2099-12-31","SMS","123456789","ACTIVE",1L,null,null,null,"a","标题","输入","交付"));
        assertThrows(PositionSkillException.class,()->service.change(owner,"payer",id,1,"pause",null));
        verifyNoInteractions(plans,scheduler);
        when(rows.change(eq(owner),eq(id),eq(2L),eq("PAUSED"),isNull(),any())).thenReturn(1);
        service.change(owner,"payer",id,2,"pause",null);
        verify(scheduler).cancel(key);
    }
    final long at=System.currentTimeMillis()-1000;
    final Dispatch due=new Dispatch("me","a","气候大会","DAILY","2099-01-01",at,"payer",pin.code(),pin.sha(),1,"linchong");
    final Pending pending=new Pending("me","a","EMAIL","a@example.org","2099-01-01",at,"task","payer",pin.code(),pin.sha(),"linchong","国际消息订阅");
    final ScheduleKey poll=new ScheduleKey("c",ToolSchedules.HANDLER,"result:"+id+":"+at,"");
    final Result accepted=new Result("accepted","ADMITTED","RESULT_COMMITTED","RESULT_COMMITTED","exec","conv","agent","output",hash("简报"));

    @Test void occurrenceCreatesOneMatterAndRegistersReviewInSameTransaction() {
        var input=new ScheduledInvocation("t",key,1);
        when(rows.due(eq("t"),eq("c"),eq(id),anyLong())).thenReturn(due).thenReturn(null);
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.place(owner,id,due)).thenReturn("task");
        when(rows.advance(eq(owner),eq(id),eq(at),anyLong(),eq("ACTIVE"),eq("PENDING"),eq("task"))).thenReturn(1);
        job.executeScheduled(input); job.executeScheduled(input);
        var order=inOrder(scheduler,manager,matters);
        order.verify(matters).place(owner,id,due);
        order.verify(scheduler).reschedule(eq(key),anyLong());
        order.verify(scheduler).reschedule(eq(poll),anyLong());
        order.verify(manager,times(2)).commit(any());
        verifyNoMoreInteractions(matters,gateway);
    }

    @Test void rejectedAssignmentRollsBackBeforePausing() {
        when(rows.due(eq("t"),eq("c"),eq(id),anyLong())).thenReturn(due);
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.place(owner,id,due)).thenThrow(new PositionSkillException(409,"TOOL_PUBLICATION_CHANGED"));
        when(rows.advance(owner,id,at,null,"PAUSED","UNAVAILABLE",null)).thenReturn(1);
        job.executeScheduled(new ScheduledInvocation("t",key,1));
        var order=inOrder(manager,rows);
        order.verify(manager).rollback(any());
        order.verify(rows).advance(owner,id,at,null,"PAUSED","UNAVAILABLE",null);
        order.verify(manager).commit(any());
        verifyNoInteractions(gateway,scheduler);
    }

    @Test void pendingWaitsAndOnlyCommittedClaimDeliversOnce() throws Exception {
        var input=new ScheduledInvocation("t",poll,1);
        when(rows.pending("t","c",id,at)).thenReturn(pending);
        when(rows.results(owner,pending)).thenReturn(List.of(new Result("pending",null,null,null,null,null,null,null,null)))
                .thenReturn(List.of(accepted));
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.readAccepted(owner,pending,accepted)).thenReturn("简报");
        when(rows.finish(owner,id,pending,"PENDING","SENDING")).thenReturn(1,0);
        when(gateway.deliver(owner,id,pending,"简报")).thenReturn("UNKNOWN");
        job.executeScheduled(input);
        verify(scheduler).reschedule(eq(poll),anyLong()); verifyNoInteractions(gateway,matters);
        job.executeScheduled(input); job.executeScheduled(input);
        var order=inOrder(manager,gateway,rows);
        order.verify(manager).commit(any());
        order.verify(gateway).deliver(owner,id,pending,"简报");
        order.verify(rows).finish(owner,id,pending,"SENDING","UNKNOWN");
        verifyNoMoreInteractions(gateway);
    }

    private String snapshot(String title,int price) {
        return cn.jia.agent.service.SkillCanonicalJson.write(java.util.Map.of("acceptanceMode","auto", "mime","text/plain",
                "priceWen",price,"title",title,"delivery","按输入交付"));
    }
    private QuickToolMapper.Scheduled document(String code,String persona,String pub) {
        return new QuickToolMapper.Scheduled(code,"{\"operation\":\"task\",\"schedulePersona\":\""+persona+"\",\"inputLabel\":\"输入\",\"publication\":"+pub+"}");
    }
    final QuickToolMapper.Owner author=new QuickToolMapper.Owner("t","c","me");
    @Test void directEntryRequiresUniqueOwnedAgent() {
        when(rows.agents(owner,"role")).thenReturn(List.of("a","b"),List.of("a"));
        assertThrows(PositionSkillException.class,()->service.resolve(owner,"role"));
        assertEquals("a",service.resolve(owner,"role"));
    }
    @Test void catalogUsesArmoryPublicationAndRechecksPersonaAndVersion() {
        var tools=mock(QuickToolMapper.class); var orders=mock(PublishedToolOrders.class);
        String pub=snapshot("国际消息订阅",0), second=snapshot("读书计划",0);
        String code2="t_"+"y".repeat(22), code3="t_"+"z".repeat(22);
        var service=new ScheduledOrders(tools,orders,null,true,true,true);
        var news=document(pin.code(),"linchong",pub); var book=document(code2,"wuyong",second);
        var paid=document(code3,"wuyong",snapshot("收费",9));
        when(tools.scheduled(author,"linchong")).thenReturn(List.of(news));
        when(tools.scheduled(author,"wuyong")).thenReturn(List.of(book,paid,news));
        when(tools.scheduledByCode(author,code2)).thenReturn(book).thenReturn(null);
        when(tools.scheduledByCode(author,code3)).thenReturn(paid);
        when(tools.scheduledByCode(author,pin.code())).thenReturn(news);
        assertEquals("国际消息订阅",service.catalog(owner,"linchong").getFirst().title());
        assertEquals(List.of(new ScheduledOrders.Tool(code2,hash(second),"读书计划","输入","按输入交付")),service.catalog(owner,"wuyong"));
        assertTrue(service.catalog(new OwnerScope("t","other","me"),"linchong").isEmpty());
        assertThrows(PositionSkillException.class,()->service.pin(owner,"payer","linchong",code2,hash(second)));
        assertThrows(PositionSkillException.class,()->service.pin(owner,"payer","wuyong",code2,hash(second)));
        assertThrows(PositionSkillException.class,()->service.pin(owner,"payer","wuyong",code3,hash(snapshot("收费",9))));
        assertThrows(PositionSkillException.class,()->service.place(owner,id,due));
        verifyNoInteractions(orders);
    }

    @Test void anotherToolUsesSameOrderPipelineWithOnlyGenericInputs() {
        var tools=mock(QuickToolMapper.class); var orders=mock(PublishedToolOrders.class);
        String code="t_"+"y".repeat(22), pub=snapshot("读书计划",0), sha=hash(pub);
        var service=new ScheduledOrders(tools,orders,null,true,true,true);
        when(tools.scheduledByCode(author,code)).thenReturn(document(code,"wuyong",pub));
        var actor=new Actor("payer","t","c","me");
        var d=new Dispatch("me","b","论语","WEEKLY","2099-01-01",at,"payer",code,sha,1,"wuyong");
        when(orders.place(eq(actor),eq(code),anyString(),eq(sha),anyString(),eq(false),eq(List.of()),eq(true)))
                .thenReturn(new PublishedToolOrders.Receipt(code,"task",sha,0,"auto","pending",null));
        assertEquals("task",service.place(owner,id,d));
        var input=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(orders).place(eq(actor),eq(code),anyString(),eq(sha),input.capture(),eq(false),eq(List.of()),eq(true));
        var payload=JsonMapper.builder().build().readValue(input.getValue(),java.util.Map.class);
        assertEquals(java.util.Set.of("from","until","period","input"),payload.keySet());
        assertEquals("论语",payload.get("input"));
    }

    @Test void exactAcceptedArtifactOnly() throws Exception {
        var exec=mock(PersonalWorkspaceExecutionService.class);
        var reader=new ScheduledOrders(null,null,exec,false,false,false);
        var own=new PersonalWorkspaceExecutionService.OwnerScope("t","c","me");
        when(exec.get(own,"exec")).thenReturn(new PersonalWorkspaceExecutionService.ExecutionView("exec","task","run","conv","agent",
                "OUTPUT_COMMITTED",null,null,1,"text/plain",List.of(),null,"CONVERSATION",null,null,null));
        byte[] bytes="简报".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(exec.openConversationOutput(own,"exec","run","output")).thenReturn(
                new PersonalWorkspaceExecutionService.ConversationDownload("exec","output","news.txt","text/plain",accepted.hash(),bytes.length,new java.io.ByteArrayInputStream(bytes)),
                new PersonalWorkspaceExecutionService.ConversationDownload("exec","output","news.txt","text/plain",accepted.hash(),bytes.length,new java.io.ByteArrayInputStream(new byte[bytes.length])));
        assertEquals("简报",reader.readAccepted(owner,pending,accepted));
        assertNull(reader.readAccepted(owner,pending,accepted));
    }
}
