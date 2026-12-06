package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.core.entity.JsonRequest;
import cn.jia.core.entity.JsonResult;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import static cn.jia.agent.position.PositionSkillException.require;

@RestController
@RequestMapping("/agent/tool-orders/{code}")
public final class PublishedToolOrdersController {
    private final PublishedToolOrders orders;
    PublishedToolOrdersController(PublishedToolOrders orders){this.orders=orders;}
    @PostMapping public ResponseEntity<?> confirm(Authentication auth,@PathVariable String code,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonRequest<Map<String,Object>> request){
        var actor=HostingRentHttp.actor(auth);var d=request==null?null:request.data();
        require(d!=null && d.keySet().equals(Set.of("publicationSha","text")) && d.get("publicationSha") instanceof String && d.get("text") instanceof String,400,"INVALID_TOOL_CONFIRMATION");
        return RunningExecutionEndpoint.ok(orders.confirm(actor,code,key,(String)d.get("publicationSha"),(String)d.get("text")));
    }
    @PostMapping("/draft") public ResponseEntity<?> tryDraft(Authentication auth,@PathVariable String code,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonRequest<Map<String,Object>> request){
        var actor=HostingRentHttp.actor(auth);var d=request==null?null:request.data();
        require(d!=null && d.keySet().equals(Set.of("draftSha","text")) && d.get("draftSha") instanceof String && d.get("text") instanceof String,400,"INVALID_TOOL_CONFIRMATION");
        return RunningExecutionEndpoint.ok(orders.tryDraft(actor,code,key,(String)d.get("draftSha"),(String)d.get("text")));
    }
    @GetMapping("/{taskId}") public ResponseEntity<?> read(Authentication auth,@PathVariable String code,@PathVariable String taskId){
        return RunningExecutionEndpoint.ok(orders.read(HostingRentHttp.actor(auth),code,taskId));
    }
    @ExceptionHandler(PositionSkillException.class) public ResponseEntity<?> denied(PositionSkillException e){return error(e.status(),e.getMessage());}
    @ExceptionHandler(HostingRentApplicationException.class) public ResponseEntity<?> authError(HostingRentApplicationException e){return error(e.status(),"TOOL_ORDER_LOGIN_REQUIRED");}
    private static ResponseEntity<?> error(int status,String code){return ResponseEntity.status(status).header("Cache-Control","private, no-store").body(JsonResult.failure(code,code));}
}
