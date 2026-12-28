package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.replacement.TeamReplacement;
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
public final class TeamReplacementController {
    private final TeamReplacement replacement;
    private final FixedTenantAdmissionPolicy admission;
    public TeamReplacementController(TeamReplacement replacement,FixedTenantAdmissionPolicy admission) {
        this.replacement=replacement; this.admission=admission;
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
        try {
            var actor=HostingRentHttp.actor(authentication);
            admission.requireAdmitted(actor.tenantId(),actor.clientId());
            return new Owner(new TeamScope(admission.businessTenantId(),actor.clientId(),actor.ownerJiacn(),taskId),actor.actorId());
        } catch (HostingRentApplicationException | IllegalArgumentException unauthorized) { throw missing(); }
    }
    @PostMapping(value="/{action:replacement-previews|replacement-confirmations}",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> post(@PathVariable String taskId,@PathVariable String action,Authentication authentication,HttpServletRequest request) {
        var actor=owner(taskId,authentication,request);
        var op=switch(action) {
            case "replacement-previews" -> "SWAP_PREVIEW";
            case "replacement-confirmations" -> "SWAP_CONFIRM";
            default -> throw invalid();
        };
        return ok(replacement.post(actor.scope(),actor.payer(),op,header(request,"Idempotency-Key"),data(request)));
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
