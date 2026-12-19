package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.core.entity.JsonRequest;
import cn.jia.core.entity.JsonResult;
import cn.jia.agent.service.AgentTaskCreationOperationService;
import cn.jia.agent.service.AgentTaskCreationOperationService.InputReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import static cn.jia.agent.position.PositionSkillException.require;

@RestController
@RequestMapping("/agent/tool-orders")
public final class PublishedToolOrdersController {
    private final PublishedToolOrders orders;
    private final ToolSubmissionWindow window=new ToolSubmissionWindow(PublishedToolOrders.SLOTS,PublishedToolOrders.PAGE-PublishedToolOrders.SLOTS,250);
    PublishedToolOrdersController(PublishedToolOrders orders){this.orders=orders;}
    @GetMapping public ResponseEntity<?> history(Authentication auth, @RequestParam org.springframework.util.MultiValueMap<String,String> query){
        var actor=HostingRentHttp.actor(auth);
        require(query.isEmpty() || (query.size()==1 && query.containsKey("before") && query.get("before").size()==1),400,"INVALID_TOOL_HISTORY_QUERY");
        return RunningExecutionEndpoint.ok(orders.history(actor,query.getFirst("before")));
    }
    @PostMapping("/{code}") public ResponseEntity<?> confirm(Authentication auth,@PathVariable String code,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonRequest<Map<String,Object>> request){
        var actor=HostingRentHttp.actor(auth);var d=request==null?null:request.data();
        require(d!=null && fields(d,"publicationSha") && d.get("publicationSha") instanceof String && d.get("text") instanceof String,400,"INVALID_TOOL_CONFIRMATION");
        return submit(actor,code,key,d,"publicationSha",false);
    }
    @PostMapping("/{code}/draft") public ResponseEntity<?> tryDraft(Authentication auth,@PathVariable String code,
            @RequestHeader("Idempotency-Key") String key,@RequestBody JsonRequest<Map<String,Object>> request){
        var actor=HostingRentHttp.actor(auth);var d=request==null?null:request.data();
        require(d!=null && fields(d,"draftSha") && d.get("draftSha") instanceof String && d.get("text") instanceof String,400,"INVALID_TOOL_CONFIRMATION");
        return submit(actor,code,key,d,"draftSha",true);
    }
    private ResponseEntity<?> submit(HostingRentHttp.Actor actor,String code,String key,Map<String,Object> data,String shaField,boolean draft){
        String sha=(String)data.get(shaField),text=(String)data.get("text");
        var inputs=attachments(data);boolean auto=Boolean.TRUE.equals(data.get("autoConsent"));
        var operation=PublishedToolOrders.operation(actor,code,key,sha,text,draft);
        var timing=new ToolSubmissionTiming();
        String outcome="error";
        try{
            var result=window.submit(actor,operation,()->{
                timing.next(ToolSubmissionTiming.Phase.BEGIN);
                return orders.submitOrder(actor,code,key,sha,text,draft,inputs,auto,null,timing);
            },()->{
                timing.next(ToolSubmissionTiming.Phase.REPLAY_LOOKUP);
                var receipt=orders.replayOnly(actor,code,key,sha,text,draft,inputs,auto);
                timing.replay();return receipt;
            });
            outcome="ok";
            return RunningExecutionEndpoint.ok(result);
        }catch(PositionSkillException e){
            outcome="rejected_"+e.status();throw e;
        }finally{timing.log(outcome);}
    }
    private static boolean fields(Map<String,Object> d,String sha){
        return d.containsKey(sha) && d.containsKey("text") && Set.of(sha,"text","attachments","autoConsent").containsAll(d.keySet()) && (!d.containsKey("autoConsent") || Boolean.TRUE.equals(d.get("autoConsent")));
    }
    static List<InputReference> attachments(Map<String,Object> data){
        if(!data.containsKey("attachments"))return List.of();
        require(data.get("attachments") instanceof List<?> list && list.size()<=32,400,"INVALID_TOOL_ATTACHMENTS");
        var refs=new ArrayList<InputReference>();
        for(Object item:(List<?>)data.get("attachments")){
            require(item instanceof Map<?,?> m && m.keySet().equals(Set.of("fileId","version")) && m.get("fileId") instanceof String id && !id.isBlank() && id.length()<=100 && m.get("version") instanceof String v && v.matches("[1-9][0-9]{0,9}") && Long.parseLong(v)<=Integer.MAX_VALUE,400,"INVALID_TOOL_ATTACHMENTS");
            var m=(Map<?,?>)item;var ref=new InputReference((String)m.get("fileId"),Integer.parseInt((String)m.get("version")),"INPUT");
            require(!refs.contains(ref),400,"INVALID_TOOL_ATTACHMENTS");refs.add(ref);
        }
        return List.copyOf(refs);
    }
    @GetMapping("/{code}/{taskId}") public ResponseEntity<?> read(Authentication auth,@PathVariable String code,@PathVariable String taskId){
        return RunningExecutionEndpoint.ok(orders.detail(HostingRentHttp.actor(auth),code,taskId));
    }
    @ExceptionHandler(AgentTaskCreationOperationService.Failure.class) public ResponseEntity<?> creationError(AgentTaskCreationOperationService.Failure e){
        return switch(e.reason()){
            case BAD_REQUEST -> error(400,"INVALID_TASK_INPUT");
            case FORBIDDEN,NOT_FOUND -> error(404,"TASK_INPUT_UNAVAILABLE");
            case IDEMPOTENCY_CONFLICT -> error(409,"TOOL_CONFIRMATION_CHANGED");
            case UNAVAILABLE -> error(503,"TASK_CREATION_UNAVAILABLE");
        };
    }
    @ExceptionHandler(PositionSkillException.class) public ResponseEntity<?> denied(PositionSkillException e){return error(e.status(),e.getMessage());}
    @ExceptionHandler(HostingRentApplicationException.class) public ResponseEntity<?> authError(HostingRentApplicationException e){return error(e.status(),"TOOL_ORDER_LOGIN_REQUIRED");}
    private static ResponseEntity<?> error(int status,String code){return ResponseEntity.status(status).header("Cache-Control","private, no-store").body(JsonResult.failure(code,code));}
}
