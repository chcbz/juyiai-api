package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.schedules.CommissionJob;
import cn.jia.agent.schedules.CommissionPlans;
import cn.jia.agent.schedules.ConversationProposals;
import cn.jia.agent.schedules.CommissionPlans.*;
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
@RequestMapping("/agent/my-schedules/plans")
@ConditionalOnProperty(name={"cyf.task.scheduling.enabled","jia.agent.commissions.enabled"},havingValue="true")
public final class CommissionController {
    private final CommissionPlans plans;
    private final ConversationProposals proposals;
    private final CommissionJob job;
    public CommissionController(CommissionPlans plans,ConversationProposals proposals,CommissionJob job){this.plans=plans;this.proposals=proposals;this.job=job;}
    @GetMapping("/notices") public ResponseEntity<?> notices(Authentication auth,HttpServletRequest request) {
        return response(Map.of("items",plans.notices(actor(auth,request))));
    }
    @GetMapping("/materials") public ResponseEntity<?> materials(Authentication auth,HttpServletRequest request) {
        return response(Map.of("items",plans.materials(actor(auth,request))));
    }
    @PostMapping("/{ref}/run-now")
    public ResponseEntity<?> runNow(Authentication auth,HttpServletRequest request,@PathVariable String ref) {
        return response(job.runNow(actor(auth,request),ref,request.getHeader("Idempotency-Key"),parse(readBounded(request),CommissionJob.Once.class)));
    }
    @GetMapping("/conversations/{chat}/proposals")
    public ResponseEntity<?> resolve(Authentication auth,HttpServletRequest request,@PathVariable String chat) {
        return response(proposals.handle(actor(auth,request),chat,"v1".equals(request.getParameter("suggestions"))?"suggest":"resolve",null));
    }
    @PostMapping("/conversations/{chat}/proposals/{action:open|revise|cancel|confirm}")
    public ResponseEntity<?> proposal(Authentication auth,HttpServletRequest request,@PathVariable String chat,@PathVariable String action) {
        return response(proposals.handle(actor(auth,request),chat,action,parse(readBounded(request),ConversationProposals.Request.class)));
    }
    private static HostingRentHttp.Actor actor(Authentication auth,HttpServletRequest request) {
        var s=scope(auth);var a=HostingRentHttp.actor(auth);
        require(s.tenantId().equals(a.tenantId()) && s.clientId().equals(a.clientId()) && s.ownerJiacn().equals(a.ownerJiacn()),403,"ACTION_FORBIDDEN");
        require("spend.v1".equals(request.getParameter("features")),422,"NOT_ELIGIBLE");return a;
    }
    private static ResponseEntity<?> response(Object value) {
        return ResponseEntity.ok().header("Cache-Control","private, no-store").header("X-Commission-Features","spend.v1").body(JsonResult.success(value));
    }
    @GetMapping public ResponseEntity<?> list(Authentication auth,HttpServletRequest request) {
        return response(Map.of("items",plans.list(actor(auth,request))));
    }
    @GetMapping("/{ref}") public ResponseEntity<?> detail(Authentication auth,HttpServletRequest request,@PathVariable String ref) {
        return response(plans.detail(actor(auth,request),ref));
    }
    @PostMapping("/preview") public ResponseEntity<?> preview(Authentication auth,HttpServletRequest request) {
        return response(plans.preview(actor(auth,request),parse(readBounded(request),Draft.class)));
    }
    @PostMapping({"","/{ref}/edit"}) public ResponseEntity<?> save(Authentication auth,HttpServletRequest request,@PathVariable(required=false) String ref) {
        return response(plans.save(actor(auth,request),ref,request.getHeader("Idempotency-Key"),parse(readBounded(request),Draft.class)));
    }
    @PostMapping("/{ref}/{action:pause|resume|delete}")
    public ResponseEntity<?> control(Authentication auth,HttpServletRequest request,@PathVariable String ref,@PathVariable String action) {
        return response(plans.control(actor(auth,request),ref,request.getHeader("Idempotency-Key"),action,parse(readBounded(request),Control.class)));
    }
    @PostMapping("/{ref}/spending/revoke") public ResponseEntity<?> revoke(Authentication auth,HttpServletRequest request,@PathVariable String ref) {
        return control(auth,request,ref,"revoke");
    }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> errorResponse(Exception failure) {
        if(failure instanceof cn.jia.agent.service.AgentTaskExecutionGrantException g) {
            String reason=switch(g.reason()) {
                case TASK_FUNDS_INSUFFICIENT -> "INSUFFICIENT_BALANCE";
                case TASK_DELIBERATION_NOT_READY -> "CAPABILITY_CHANGED";
                case TASK_QUOTE_UNAVAILABLE -> "PRICE_UNKNOWN";
                default -> "COMMISSION_UNAVAILABLE";
            };
            return ResponseEntity.status(g.status()).header("Cache-Control","private, no-store").body(JsonResult.failure(reason,"未派单"));
        }
        int status=failure instanceof AuthenticationFailure a ? (a.forbidden?403:401)
                : failure instanceof HostingRentApplicationException h ? h.status()
                : failure instanceof PositionSkillException p ? p.status()
                : failure instanceof RequestFailure || failure instanceof IllegalArgumentException || failure instanceof java.time.DateTimeException ? 400 : 503;
        String code=failure instanceof PositionSkillException p?p.getMessage():"COMMISSION_UNAVAILABLE";
        return ResponseEntity.status(status).header("Cache-Control","private, no-store").body(JsonResult.failure(code,"定时委托未确认"));
    }
}
