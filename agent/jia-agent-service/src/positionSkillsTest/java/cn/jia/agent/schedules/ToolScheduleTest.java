package cn.jia.agent.schedules;

import cn.jia.agent.api.MySchedulesController;
import cn.jia.agent.messaging.VideoResultSkill;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import cn.jia.agent.api.PublishedToolOrders;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import cn.jia.agent.service.ToolResultActions;
import java.util.Map;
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
    final TaskService plans=mock(TaskService.class);
    final FixedTenantAdmissionPolicy scope=new FixedTenantAdmissionPolicy("t","c");
    final ScheduledOrders matters=mock(ScheduledOrders.class);
    final VideoResultSkill videos=mock(VideoResultSkill.class);
    final ToolSchedules service=new ToolSchedules(rows,scheduler,plans,scope,matters,videos);
    final PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    final ToolScheduleJob job=new ToolScheduleJob(rows,scheduler,scope,manager,matters);
    final Pin pin=new Pin("payer","t_"+"x".repeat(22),"a".repeat(64),"linchong","国际消息订阅","关注内容","简报","message-send");
    final OwnerScope owner=new OwnerScope("t","c","me");
    final String id="4a4e4a5d-8cfc-44b9-a293-321cf3b9bfab";
    final Fields fields=new Fields("气候大会","DAILY","2099-12-31",Map.of("channel","WECHAT","account","news_friend"));
    final ScheduleKey key=ToolSchedules.key(owner,id);

    @Test void videoAccountIsPinnedByRuntimeAndNeverReplacedOnEditOrResume(){
        var video=new Pin("payer",pin.code(),pin.sha(),"linchong","视频","主题","简报",VideoResultSkill.KEY);
        var subject=new Scope("t","c","me","a");
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.pin(owner,"payer","linchong",pin.code(),pin.sha())).thenReturn(video);
        when(videos.boundMid(subject,pin.sha())).thenReturn("123");
        var form=new Fields("主题","DAILY","2099-12-31",Map.of("channel","EMAIL","account","test@example.org","publish","PUBLIC"));
        var saved=new Fields("主题","DAILY","2099-12-31",Map.of("channel","EMAIL","account","test@example.org","publish","PUBLIC","mid","123"));
        when(rows.insert(eq(owner),eq(id),eq("a"),anyString(),eq(saved),anyLong(),anyLong(),eq(video))).thenReturn(1);
        assertThrows(PositionSkillException.class,()->service.create(owner,"payer",id,"a",pin.code(),pin.sha(),fields));
        service.create(owner,"payer",id,"a",pin.code(),pin.sha(),form);
        when(rows.pin(owner,id)).thenReturn(video);
        when(rows.lock(owner,id)).thenReturn(new Item(id,2,saved.input(),saved.period(),saved.endDate(),saved.parametersJson(),
                "PAUSED",null,null,null,null,"a",video.title(),video.inputLabel(),video.delivery(),video.resultSkill(),pin.code(),pin.sha(),null,0));
        when(videos.boundMid(subject,pin.sha())).thenReturn("456");
        assertEquals("VIDEO_ACCOUNT_CHANGED",assertThrows(PositionSkillException.class,()->service.create(owner,"payer",id,"a",pin.code(),pin.sha(),saved)).getMessage());
        for(String action:List.of("edit","resume"))
            assertEquals("VIDEO_ACCOUNT_CHANGED",assertThrows(PositionSkillException.class,()->service.change(owner,"payer",id,2,action,action.equals("edit")?form:null)).getMessage());
        verify(scheduler).reschedule(eq(key),anyLong());
    }
    @Test void firstPeriodicWindowCoversOnePeriodThenUsesActualCursor(){
        var end=java.time.ZonedDateTime.parse("2026-12-15T20:30+08:00[Asia/Shanghai]");
        var created=end.minusMinutes(7).toInstant().toEpochMilli();
        var daily=Map.<String,Object>of("mode","CALENDAR","unit","DAYS");
        assertEquals(end.minusDays(1),ScheduledOrders.windowStart(daily,end,null,created));
        assertEquals(end.minusHours(3),ScheduledOrders.windowStart(Map.of("mode","INTERVAL","every",3,"unit","HOURS"),end,null,created));
        assertEquals(end.minusMinutes(7),ScheduledOrders.windowStart(Map.of("mode","ONCE"),end,null,created));
        assertEquals(end.minusMinutes(7),ScheduledOrders.windowStart(daily,end,created,0));
    }
    @Test void mapperBindsOptionalParametersAsJson(){
        var meta=org.apache.ibatis.reflection.SystemMetaObject.forObject(fields);
        assertEquals(fields.parametersJson(),meta.getValue("parametersJson"));
        assertEquals(fields.parameters(),ToolResultActions.decode(fields.parametersJson()));
    }
    @Test void wireAndOwnership() throws Exception {
        when(rows.persona("t","c","me","a")).thenReturn(null);
        var mvc=MockMvcBuilders.standaloneSetup(new MySchedulesController(service)).build();
        var jwt=Jwt.withTokenValue("fixture").header("alg","none").subject("payer").claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        var auth=new JwtAuthenticationToken(jwt,List.of());
        String json="""
            {"protocolVersion":1,"requestId":"subscribe","data":{"id":"4a4e4a5d-8cfc-44b9-a293-321cf3b9bfab","agentId":"a","autoConsent":true,
            "code":"%s","publicationSha":"%s","fields":{"input":"气候大会","period":"DAILY","endDate":"2099-12-31","parameters":{"channel":"WECHAT","account":"news_friend"}}}}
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
    @Test void listBindsEditingToOriginalPublication() throws Exception {
        var item=new Item(id,2,fields.input(),fields.period(),fields.endDate(),fields.parametersJson(),
                "ACTIVE",1L,null,null,null,"a",pin.title(),pin.inputLabel(),pin.delivery(),pin.resultSkill(),pin.code(),pin.sha(),null,0);
        when(rows.list(owner)).thenReturn(List.of(item));
        var mvc=MockMvcBuilders.standaloneSetup(new MySchedulesController(service)).build();
        var jwt=Jwt.withTokenValue("fixture").header("alg","none").subject("payer").claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        var get=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/agent/my-schedules");
        mvc.perform(get).andExpect(status().isUnauthorized());
        var response=mvc.perform(get.principal(new JwtAuthenticationToken(jwt,List.of()))).andExpect(status().isOk()).andReturn();
        var row=JsonMapper.builder().build().readTree(response.getResponse().getContentAsByteArray()).at("/data/items/0");
        assertEquals(pin.code(),row.get("code").asString());
        assertEquals(pin.sha(),row.get("publicationSha").asString());
        assertEquals(2,row.get("revision").asInt());
        verifyNoInteractions(matters,scheduler);
    }
    @Test void dateBoundaries() {
        long now=Instant.parse("2026-12-12T01:00:00Z").toEpochMilli();
        assertEquals(Instant.parse("2026-12-14T01:00:00Z").toEpochMilli(),ToolSchedules.next("WEEKLY",now));
        assertEquals(Instant.parse("2027-01-01T01:00:00Z").toEpochMilli(),ToolSchedules.next("MONTHLY",now));
        var today=new Fields("x","DAILY","2026-12-12",null);
        assertEquals(now,ToolSchedules.validate(today,now-1));
        assertThrows(PositionSkillException.class,()->ToolSchedules.validate(today,now));
        assertThrows(PositionSkillException.class,()->ToolResultActions.validate("message-send",Map.of("channel","SMS","account","13800000000")));
    }
    @Test void otherOwnerOrStaleRevisionCannotCancel() {
        when(rows.lockReminder(owner,1)).thenReturn(null);
        assertThrows(PositionSkillException.class,()->service.cancelReminder(owner,1));
        assertThrows(PositionSkillException.class,()->service.change(owner,"payer",id,1,"delete",null));
        when(rows.lock(owner,id)).thenReturn(new Item(id,2,"x","DAILY","2099-12-31",null,"ACTIVE",1L,null,null,null,"a","标题","输入","交付",null,pin.code(),pin.sha(),null,0));
        assertThrows(PositionSkillException.class,()->service.change(owner,"payer",id,1,"pause",null));
        verifyNoInteractions(plans,scheduler);
        when(rows.change(eq(owner),eq(id),eq(2L),eq("PAUSED"),isNull(),any())).thenReturn(1);
        service.change(owner,"payer",id,2,"pause",null);
        verify(scheduler).cancel(key);
    }
    final long at=System.currentTimeMillis()-1000;
    final Dispatch due=new Dispatch("me","a","气候大会","DAILY","2099-01-01",at,"payer",pin.code(),pin.sha(),1,"linchong",fields.parametersJson(),null,0,null,at-1);
    @Test void occurrenceOnlyCreatesOneMatterAndSchedulesNextRun() {
        var input=new ScheduledInvocation("t",key,1);
        when(rows.due(eq("t"),eq("c"),eq(id),anyLong())).thenReturn(due).thenReturn(null);
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.place(owner,id,due)).thenReturn("task");
        when(rows.advance(eq(owner),eq(id),eq(at),anyLong(),eq("ACTIVE"),eq("CREATED"),eq("task"))).thenReturn(1);
        job.executeScheduled(input); job.executeScheduled(input);
        verify(rows).recordRun(eq(owner),eq(id),eq(due),anyString(),anyLong(),eq("CREATED"),isNull(),eq("task"),
                argThat(v->!v.contains("news_friend")),anyString());
        var order=inOrder(scheduler,manager,matters);
        order.verify(matters).place(owner,id,due);
        order.verify(scheduler).reschedule(eq(key),anyLong());
        verifyNoMoreInteractions(scheduler);
        order.verify(manager,times(2)).commit(any());
        verifyNoMoreInteractions(matters);
    }

    @Test void rejectedAssignmentRollsBackBeforePausing() {
        when(rows.due(eq("t"),eq("c"),eq(id),anyLong())).thenReturn(due);
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.place(owner,id,due)).thenThrow(new PositionSkillException(409,"TOOL_PUBLICATION_CHANGED"));
        when(rows.advance(owner,id,at,null,"PAUSED","UNAVAILABLE",null)).thenReturn(1);
        job.executeScheduled(new ScheduledInvocation("t",key,1));
        var order=inOrder(manager,rows);
        order.verify(manager).rollback(any());
        order.verify(rows).recordRun(eq(owner),eq(id),eq(due),anyString(),anyLong(),eq("REJECTED"),eq("UNAVAILABLE"),
                isNull(),anyString(),anyString());
        order.verify(rows).advance(owner,id,at,null,"PAUSED","UNAVAILABLE",null);
        order.verify(manager).commit(any());
        verifyNoInteractions(scheduler);
    }

    @Test void ordinaryScheduleNeedsNoRecipientAndCannotInjectAnAction(){
        var plain=new Pin("payer",pin.code(),pin.sha(),"linchong","统计","输入","生成报表",null);
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.pin(owner,"payer","linchong",pin.code(),pin.sha())).thenReturn(plain);
        assertThrows(PositionSkillException.class,()->service.create(owner,"payer",id,"a",pin.code(),pin.sha(),fields));
        var ordinary=new Fields("周报","WEEKLY","2099-12-31",null);
        when(rows.insert(eq(owner),eq(id),eq("a"),anyString(),eq(ordinary),anyLong(),anyLong(),eq(plain))).thenReturn(1);
        service.create(owner,"payer",id,"a",pin.code(),pin.sha(),ordinary);
        verify(scheduler).reschedule(eq(key),anyLong());
        assertThrows(PositionSkillException.class,()->ToolResultActions.validate("message-send",null));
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
        var service=new ScheduledOrders(tools,orders,true,true,true);
        var news=document(pin.code(),"linchong",pub); var book=document(code2,"wuyong",second);
        var paid=document(code3,"wuyong",snapshot("收费",9));
        when(tools.scheduled(author,"linchong")).thenReturn(List.of(news));
        when(tools.scheduled(author,"wuyong")).thenReturn(List.of(book,paid,news));
        when(tools.scheduledByCode(author,code2)).thenReturn(book).thenReturn(null);
        when(tools.scheduledByCode(author,code3)).thenReturn(paid);
        when(tools.scheduledByCode(author,pin.code())).thenReturn(news);
        assertEquals("国际消息订阅",service.catalog(owner,"linchong").getFirst().title());
        assertEquals(List.of(new ScheduledOrders.Tool(code2,hash(second),"读书计划","输入","按输入交付",null)),service.catalog(owner,"wuyong"));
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
        var service=new ScheduledOrders(tools,orders,true,true,true);
        when(tools.scheduledByCode(author,code)).thenReturn(document(code,"wuyong",pub));
        var actor=new Actor("payer","t","c","me");
        var d=new Dispatch("me","b","论语","WEEKLY","2099-01-01",at,"payer",code,sha,1,"wuyong",null,null,0,null,at-1);
        when(orders.place(eq(actor),eq(code),anyString(),eq(sha),anyString(),eq(false),eq(List.of()),eq(true),isNull()))
                .thenReturn(new PublishedToolOrders.Receipt(code,"task",sha,0,"auto","pending",null));
        assertEquals("task",service.place(owner,id,d));
        var input=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(orders).place(eq(actor),eq(code),anyString(),eq(sha),input.capture(),eq(false),eq(List.of()),eq(true),isNull());
        var payload=JsonMapper.builder().build().readValue(input.getValue(),java.util.Map.class);
        assertEquals(java.util.Set.of("from","until","period","input"),payload.keySet());
        assertEquals("论语",payload.get("input"));
    }

    @Test void onlyExactCommittedArtifactMayInvokeSkill() throws Exception {
        var exec=mock(PersonalWorkspaceExecutionService.class);
        var skill=mock(cn.jia.agent.messaging.MessageSendSkill.class);
        var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var reader=new ToolResultActions(exec,skill,null,db);
        var artifact=new ToolResultActions.Artifact("task","exec","conv","agent","output",hash("简报"));
        String action="{\"protocol\":\"runtime-v1\",\"skill\":\"message-send\",\"agent\":\"a\",\"title\":\"简报\",\"parameters\":"+fields.parametersJson()+",\"deadline\":9999999999999}";
        var own=new PersonalWorkspaceExecutionService.OwnerScope("t","c","me");
        when(exec.get(own,"exec")).thenReturn(new PersonalWorkspaceExecutionService.ExecutionView("exec","task","run","conv","agent",
                "OUTPUT_COMMITTED",null,null,1,"text/plain",List.of(),null,"CONVERSATION",null,null,null));
        byte[] bytes="简报".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(exec.openConversationOutput(own,"exec","run","output")).thenReturn(
                new PersonalWorkspaceExecutionService.ConversationDownload("exec","output","news.txt","text/plain",artifact.sha(),bytes.length,new java.io.ByteArrayInputStream(bytes)),
                new PersonalWorkspaceExecutionService.ConversationDownload("exec","output","news.txt","text/plain",artifact.sha(),bytes.length,new java.io.ByteArrayInputStream(new byte[bytes.length])));
        assertThrows(cn.jia.agent.service.TaskResultActionService.Pending.class,()->reader.execute(own,"order",action,artifact));
        assertFalse(reader.execute(own,"order",action,artifact));
        assertFalse(reader.execute(own,"order",action.replace("runtime-v1","unknown"),artifact));
        verifyNoInteractions(skill);
    }

    @Test void previewUsesOnlyTimeFieldsAndDoesNotArmAnything() throws Exception {
        var mvc=MockMvcBuilders.standaloneSetup(new MySchedulesController(service)).build();
        var jwt=Jwt.withTokenValue("fixture").header("alg","none").subject("payer").claim("tenant_id","t").claim("client_id","c").claim("jiacn","me").build();
        String json="""
            {"protocolVersion":1,"requestId":"preview","data":{"rule":{"mode":"INTERVAL","every":90,"unit":"MINUTES","count":2,"start":"2099-01-01T09:00"}}}
            """;
        var req=post("/agent/my-schedules/preview").contentType("application/json").content(json);
        mvc.perform(req).andExpect(status().isUnauthorized());
        var response=mvc.perform(req.principal(new JwtAuthenticationToken(jwt,List.of()))).andExpect(status().isOk()).andReturn();
        var times=JsonMapper.builder().build().readTree(response.getResponse().getContentAsByteArray()).at("/data/times");
        assertEquals(2,times.size()); assertEquals("2099-01-01T10:30+08:00",times.get(1).asString());
        mvc.perform(req.content(json.replace("INTERVAL","CRON"))).andExpect(status().isBadRequest());
        verifyNoInteractions(scheduler,rows,matters);
    }
    @Test void finalOccurrenceEndsWithoutAnotherWake() {
        var f=new Fields("x",null,null,null,Map.of("mode","INTERVAL","every",90,"unit","MINUTES","count",2,"start","2020-01-01T09:00"));
        assertEquals(f.ruleJson(),org.apache.ibatis.reflection.SystemMetaObject.forObject(f).getValue("ruleJson"));
        var d=new Dispatch("me","a","x","RULE","9999-12-31",at,"payer",pin.code(),pin.sha(),1,"linchong",null,f.ruleJson(),1,at-5400000,at-6000000);
        when(rows.due(eq("t"),eq("c"),eq(id),anyLong())).thenReturn(d);
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.place(owner,id,d)).thenReturn("task");
        when(rows.advance(owner,id,at,null,"ENDED","CREATED","task")).thenReturn(1);
        job.executeScheduled(new ScheduledInvocation("t",key,1));
        verify(rows).advance(owner,id,at,null,"ENDED","CREATED","task");
        verifyNoInteractions(scheduler);
    }

    @Test void newScheduleBindsRuleToReceiptAndPreview() {
        var rule=Map.<String,Object>of("mode","INTERVAL","every",90,"unit","MINUTES","count",2,"start","2099-01-01T09:00");
        var f=new Fields(fields.input(),null,null,fields.parameters(),rule);
        var stored=new Fields(f.input(),"RULE","9999-12-31",f.parameters(),rule);
        long first=Instant.parse("2099-01-01T01:00:00Z").toEpochMilli();
        when(rows.persona("t","c","me","a")).thenReturn("linchong");
        when(matters.pin(owner,"payer","linchong",pin.code(),pin.sha())).thenReturn(pin);
        when(rows.insert(eq(owner),eq(id),eq("a"),anyString(),eq(stored),eq(first),anyLong(),eq(pin))).thenAnswer(call->{
            when(rows.receipt(owner,id)).thenReturn(new Receipt(call.getArgument(3),"ACTIVE"));return 1;
        });
        service.create(owner,"payer",id,"a",pin.code(),pin.sha(),f);
        service.create(owner,"payer",id,"a",pin.code(),pin.sha(),f);
        verify(scheduler).reschedule(key,first);
        assertEquals("2099-01-01T09:00+08:00",service.preview(owner,rule,null).getFirst());
        var changed=new java.util.HashMap<>(rule);changed.put("every",91);
        assertThrows(PositionSkillException.class,()->service.create(owner,"payer",id,"a",pin.code(),pin.sha(),
                new Fields(f.input(),null,null,f.parameters(),changed)));
        assertThrows(PositionSkillException.class,()->service.preview(owner,rule,"not-mine"));
    }
}
