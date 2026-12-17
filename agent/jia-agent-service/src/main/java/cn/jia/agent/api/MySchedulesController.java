package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.mapper.ToolScheduleMapper.Fields;
import cn.jia.agent.schedules.ToolSchedules;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.core.entity.JsonResult;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import static cn.jia.agent.api.HallRequestDraftController.*;
import static cn.jia.agent.position.PositionSkillException.require;

@RestController
@RequestMapping("/agent/my-schedules")
@ConditionalOnProperty(name="cyf.task.scheduling.enabled", havingValue="true")
public final class MySchedulesController {
    private final ToolSchedules schedules;
    private cn.jia.agent.schedules.CommissionPlans commissions;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setCommissions(cn.jia.agent.schedules.CommissionPlans plans) { this.commissions=plans; }
    public MySchedulesController(ToolSchedules schedules) { this.schedules=schedules; }
    record Create(String id, String agentId, String schedulePersona, String code, String publicationSha, Fields fields,Boolean autoConsent) {}
    record Change(Long revision, Fields fields,Boolean autoConsent) {}
    record Cancel(String id) {}

    @GetMapping public ResponseEntity<?> list(Authentication auth) {
        var owner=scope(auth);var page=schedules.list(owner);
        if(commissions==null || !"0".equals(owner.tenantId()))return RunningExecutionEndpoint.ok(page);
        HostingRentHttp.actor(auth);
        return RunningExecutionEndpoint.ok(Map.of("items",page.items(),"reminders",page.reminders(),"commissionFeature","spend.v1"));
    }
    @GetMapping("/plans/{planId}/runs")
    public ResponseEntity<?> history(Authentication auth,@PathVariable String planId,@RequestParam(required=false) String cursor,@RequestParam(required=false) String filter) {
        require(filter==null || java.util.Set.of("CREATED","FAILED","DONE","TODO","SKIPPED","REJECTED").contains(filter),400,"INVALID_FILTER");
        var owner=scope(auth);
        if(commissions!=null && planId.startsWith("c_"))return RunningExecutionEndpoint.ok(commissions.history(HostingRentHttp.actor(auth),planId,cursor,filter));
        return RunningExecutionEndpoint.ok(schedules.history(owner,planId,cursor,filter));
    }
    @GetMapping("/source")
    public ResponseEntity<?> source(Authentication auth,@RequestParam String taskId) {
        var owner=scope(auth);var source=schedules.source(owner,taskId);
        if(source==null && commissions!=null && "0".equals(owner.tenantId()))source=commissions.source(HostingRentHttp.actor(auth),taskId);
        return RunningExecutionEndpoint.ok(source==null?Map.of():Map.of("scheduleSource",source));
    }
    @GetMapping("/tools") public ResponseEntity<?> tools(Authentication auth,@RequestParam String agentId) {
        return RunningExecutionEndpoint.ok(schedules.tools(scope(auth),agentId));
    }
    record Preview(Map<String,Object> rule,String id) {}
    @PostMapping("/preview") public ResponseEntity<?> preview(Authentication auth,HttpServletRequest request) {
        var owner=scope(auth);
        var data=parse(readBounded(request),Preview.class);
        return RunningExecutionEndpoint.ok(Map.of("times",schedules.preview(owner,data.rule(),data.id())));
    }
    @PostMapping("/subscriptions") public ResponseEntity<?> create(Authentication auth,HttpServletRequest request) {
        var owner=scope(auth);
        var data=parse(readBounded(request),Create.class);
        require(Boolean.TRUE.equals(data.autoConsent()),400,"CONSENT_REQUIRED");
        schedules.create(owner,HostingRentHttp.actor(auth).actorId(),data.id(),
                data.agentId()==null?schedules.resolve(owner,data.schedulePersona()):data.agentId(),data.code(),data.publicationSha(),data.fields());
        return RunningExecutionEndpoint.ok(Map.of("id",data.id()));
    }
    @PostMapping("/subscriptions/{id}/{action:edit|pause|resume|delete}")
    public ResponseEntity<?> change(Authentication auth,@PathVariable String id,@PathVariable String action,HttpServletRequest request) {
        var owner=scope(auth);
        var data=parse(readBounded(request),Change.class);
        require(data.revision()!=null && action.equals("edit")== (data.fields()!=null),400,"INVALID_SUBSCRIPTION");
        require(!action.equals("edit") || Boolean.TRUE.equals(data.autoConsent()),400,"CONSENT_REQUIRED");
        schedules.change(owner,HostingRentHttp.actor(auth).actorId(),id,data.revision(),action,data.fields());
        return RunningExecutionEndpoint.ok(Map.of("id",id));
    }
    @PostMapping("/reminders/cancel") public ResponseEntity<?> cancel(Authentication auth,HttpServletRequest request) {
        var owner=scope(auth);
        var data=parse(readBounded(request),Cancel.class);
        require(data.id()!=null && data.id().matches("[1-9][0-9]{0,18}"),400,"INVALID_REMINDER");
        schedules.cancelReminder(owner,Long.parseLong(data.id()));
        return RunningExecutionEndpoint.ok(Map.of("id",data.id()));
    }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> errorResponse(Exception failure) {
        int status=failure instanceof AuthenticationFailure a ? (a.forbidden?403:401)
                : failure instanceof HostingRentApplicationException h ? h.status()
                : failure instanceof PositionSkillException p ? p.status()
                : failure instanceof RequestFailure || failure instanceof IllegalArgumentException ? 400 : 503;
        String code=failure instanceof PositionSkillException p?p.getMessage():"SCHEDULE_UNAVAILABLE";
        return ResponseEntity.status(status).header("Cache-Control","private, no-store")
                .body(JsonResult.failure(code,"定时任务操作未完成"));
    }
}
