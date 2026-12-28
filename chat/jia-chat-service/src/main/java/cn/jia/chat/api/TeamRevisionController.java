package cn.jia.chat.api;

import cn.jia.agent.team.*;
import cn.jia.chat.service.TeamChatService;
import cn.jia.core.entity.JsonResult;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;

@RestController
@RequestMapping("/chat/conversations/{conversationId}/team-revisions")
public final class TeamRevisionController {
    private final TeamChatService service;
    private final FixedTenantAdmissionPolicy admission;
    public TeamRevisionController(TeamChatService service,FixedTenantAdmissionPolicy admission) {
        this.service=service; this.admission=admission;
    }
    private record Owner(TeamScope scope,String payer,String key) { }
    private Owner owner(String conversation,HttpServletRequest request,Authentication auth) {
        require(request.getQueryString()==null);
        var actor=TeamChatWire.actor(auth,admission,request);
        String key=TeamChatWire.key(request);
        var scope=service.resolve(admission.businessTenantId(),actor.clientId(),actor.ownerJiacn(),conversation);
        var allowed=request.getAttribute("cyf.team.grey.allowedTasks");
        if (allowed!=null && (!(allowed instanceof java.util.Set<?> ids) || !ids.contains(scope.taskId()))) throw missing();
        return new Owner(scope,actor.actorId(),key);
    }
    @PostMapping(consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> revise(@PathVariable String conversationId,HttpServletRequest request,Authentication authentication) {
        var owner=owner(conversationId,request,authentication);
        var command=TeamChatWire.revision(request);
        if (!owner.scope().taskId().equals(command.task())) throw missing();
        return ok(service.revise(owner.scope(),owner.payer(),conversationId,owner.key(),command.action()));
    }
    @GetMapping("/request")
    public ResponseEntity<?> receipt(@PathVariable String conversationId,HttpServletRequest request,Authentication authentication) {
        var owner=owner(conversationId,request,authentication);
        return ok(service.receipt(owner.scope(),owner.payer(),conversationId,owner.key()));
    }
    private static ResponseEntity<?> ok(Object value) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL,"private, no-store").body(JsonResult.success(value));
    }
    @ExceptionHandler(TeamPortException.class)
    public ResponseEntity<?> failure(TeamPortException error) {
        return ResponseEntity.status(error.status()).header(HttpHeaders.CACHE_CONTROL,"private, no-store")
                .body(JsonResult.failure(error.code(),error.code()));
    }
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<?> unknown(RuntimeException error) { return failure(unavailable()); }
}
