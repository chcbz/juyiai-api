package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.team.*;
import cn.jia.core.config.ApiJsonInput;
import cn.jia.core.entity.JsonResult;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.economy.task.TaskBillingException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;

@RestController
@RequestMapping("/agent/tasks/{taskId}/team")
public final class TeamTaskController {
    private final TeamTasks tasks;
    private final TeamOperations operations;
    private final FixedTenantAdmissionPolicy admission;
    public TeamTaskController(TeamTasks tasks,TeamOperations operations,FixedTenantAdmissionPolicy admission) {
        this.tasks=tasks; this.operations=operations; this.admission=admission;
    }
    private record Owner(TeamScope scope,String payer) {}
    private static String header(HttpServletRequest request,String key) {
        var values=Collections.list(request.getHeaders(key));
        if (values.size()!=1) throw invalid();
        return values.getFirst();
    }
    private Owner owner(String taskId,Authentication authentication,HttpServletRequest request) {
        if (!"team-2".equals(request.getHeader("Team-Protocol"))) throw new TeamFailure("TEAM_CAPABILITY_REQUIRED");
        header(request,"Team-Protocol");
        require(TeamPlan.id(taskId) && request.getQueryString()==null);
        if ("GET".equals(request.getMethod())) require(request.getContentLengthLong()<=0 && request.getHeader("Transfer-Encoding")==null);
        try {
            var actor=HostingRentHttp.actor(authentication);
            admission.requireAdmitted(actor.tenantId(),actor.clientId());
            return new Owner(new TeamScope(admission.businessTenantId(),actor.clientId(),actor.ownerJiacn(),taskId),actor.actorId());
        } catch (HostingRentApplicationException | IllegalArgumentException unauthorized) { throw missing(); }
    }
    @GetMapping("/options")
    public ResponseEntity<?> options(@PathVariable String taskId,Authentication authentication,HttpServletRequest request) {
        var a=owner(taskId,authentication,request);
        return ok(tasks.options(a.scope(),a.payer()));
    }
    @GetMapping
    public ResponseEntity<?> snapshot(@PathVariable String taskId,Authentication authentication,HttpServletRequest request) {
        var a=owner(taskId,authentication,request);
        return ok(tasks.snapshot(a.scope(),a.payer()));
    }
    @GetMapping("/mandates/{mandateId}")
    public ResponseEntity<?> mandate(@PathVariable String taskId,@PathVariable String mandateId,Authentication authentication,HttpServletRequest request) {
        var a=owner(taskId,authentication,request);
        return ok(tasks.mandate(a.scope(),a.payer(),mandateId));
    }
    @GetMapping("/operations/request")
    public ResponseEntity<?> operation(@PathVariable String taskId,Authentication authentication,HttpServletRequest request) {
        var a=owner(taskId,authentication,request);
        return ok(operations.lookup(a.scope(),a.payer(),header(request,"Team-Operation"),header(request,"Idempotency-Key")));
    }
    @PostMapping(value="/{action:previews|confirmations|controls|answers|mandates|mandate-previews}",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> post(@PathVariable String taskId,@PathVariable String action,Authentication authentication,HttpServletRequest request) {
        var a=owner(taskId,authentication,request);
        String op=switch(action) {
            case "previews" -> "PREVIEW";
            case "confirmations" -> "CONFIRM";
            case "controls" -> "CONTROL";
            case "answers" -> "ANSWER";
            case "mandates" -> "MANDATE";
            case "mandate-previews" -> "MANDATE_PREVIEW";
            default -> throw invalid();
        };
        return ok(tasks.post(a.scope(),a.payer(),op,header(request,"Idempotency-Key"),"",data(request)));
    }
    @PostMapping(value="/mandates/{mandateId}/revocations",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> revoke(@PathVariable String taskId,@PathVariable String mandateId,Authentication authentication,HttpServletRequest request) {
        var a=owner(taskId,authentication,request);
        return ok(tasks.post(a.scope(),a.payer(),"REVOKE",header(request,"Idempotency-Key"),mandateId,data(request)));
    }
    private static Map<String,Object> data(HttpServletRequest request) {
        try {
            byte[] bytes=ApiJsonInput.readData(request,131072,false);
            return TeamJson.object(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (IOException | org.springframework.http.converter.HttpMessageNotReadableException bad) { throw invalid(); }
    }
    private static ResponseEntity<?> ok(Object data) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL,"private, no-store").body(JsonResult.success(data));
    }
    @ExceptionHandler(TeamFailure.class)
    public ResponseEntity<?> failure(TeamFailure failure) {
        return ResponseEntity.status(failure.status()).header(HttpHeaders.CACHE_CONTROL,"private, no-store")
                .body(JsonResult.failure(failure.code(),failure.code()));
    }
    @ExceptionHandler({TaskBillingException.class,cn.jia.economy.exception.EconomyPostingException.class})
    public ResponseEntity<?> billingFailure(RuntimeException problem) { return failure(new TeamFailure("HOLD_UNAVAILABLE")); }
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<?> unknown(RuntimeException problem) { return failure(unavailable()); }
}
