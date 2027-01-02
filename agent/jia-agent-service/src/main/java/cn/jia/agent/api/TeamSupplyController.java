package cn.jia.agent.api;

import cn.jia.agent.team.TeamJson;
import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.agent.service.AgentTaskExecutionGrantService.Scope;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.core.config.ApiJsonInput;
import cn.jia.core.entity.JsonResult;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.economy.task.TaskBillingException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;

/** Provider confirmation of a pre-approved isolated offer. No wallet, price or actor fields on writes. */
@RestController
@Profile("grey & !prod & !production")
@ConditionalOnProperty(name="cyf.team.supply.enabled",havingValue="true")
@RequestMapping("/agent/{agentId}/team-supply")
public final class TeamSupplyController {
    private static final String VIEW="Team-Supply-View";
    private final TeamSupplyService service;
    private final FixedTenantAdmissionPolicy admission;
    public TeamSupplyController(TeamSupplyService service,FixedTenantAdmissionPolicy admission) {
        this.service=service;
        this.admission=admission;
    }
    private Scope owner(String agent,String approval,HttpServletRequest request,Authentication auth) {
        if (!agent.equals(request.getAttribute("cyf.team.grey.supplyAgent"))
                || !Objects.equals(approval,request.getAttribute("cyf.team.grey.supplyApproval"))) throw missing();
        require(request.getQueryString()==null && request.getHeader("Team-Protocol")==null);
        if (approval!=null) require(request.getHeader(VIEW)==null);
        if ("GET".equals(request.getMethod())) require(request.getContentLengthLong()<=0 && request.getHeader("Transfer-Encoding")==null);
        try {
            var actor=HostingRentHttp.actor(auth);
            admission.requireAdmitted(actor.tenantId(),actor.clientId());
            return new Scope(admission.businessTenantId(),actor.clientId(),actor.ownerJiacn());
        } catch (HostingRentApplicationException | IllegalArgumentException denied) { throw missing(); }
    }
    private static String key(HttpServletRequest request) {
        var keys=Collections.list(request.getHeaders("Idempotency-Key"));
        require(keys.size()==1 && keys.getFirst().matches("[A-Za-z0-9_-]{16,100}"));
        return keys.getFirst();
    }
    @GetMapping
    public ResponseEntity<?> list(@PathVariable String agentId,HttpServletRequest request,Authentication auth) {
        var scope=owner(agentId,null,request,auth);
        require(request.getHeader("Idempotency-Key")==null);
        var views=Collections.list(request.getHeaders(VIEW));
        if (views.isEmpty()) return ok(Map.of("agentId",agentId,"items",service.list(scope,agentId)));
        require(views.equals(List.of("recent-earnings")));
        // A bounded owner-only summary. Neither the ledger cursor nor a live offer is part of this view.
        var credits=service.earnings(scope,agentId,null,5).rows().stream().map(row->Map.of(
                "postedAt",row.postedAt(),"status",row.status(),
                "net",Map.of("amountMinor",Long.toString(row.netWen()),"currency","WEN"))).toList();
        return ok(Map.of("agentId",agentId,"recentEarnings",credits));
    }
    @GetMapping("/{approvalId}")
    public ResponseEntity<?> terms(@PathVariable String agentId,@PathVariable String approvalId,HttpServletRequest request,Authentication auth) {
        var scope=owner(agentId,approvalId,request,auth);
        require(request.getHeader("Idempotency-Key")==null);
        return ok(service.terms(scope,agentId,approvalId));
    }
    @GetMapping("/{approvalId}/request")
    public ResponseEntity<?> receipt(@PathVariable String agentId,@PathVariable String approvalId,HttpServletRequest request,Authentication auth) {
        var scope=owner(agentId,approvalId,request,auth);
        return ok(service.receipt(scope,agentId,approvalId,key(request)));
    }
    @PutMapping(value="/{approvalId}",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> write(@PathVariable String agentId,@PathVariable String approvalId,HttpServletRequest request,Authentication auth) {
        var scope=owner(agentId,approvalId,request,auth);
        String key=key(request);
        Map<String,Object> data;
        try {
            var bytes=ApiJsonInput.readData(request,4096,false);
            data=TeamJson.object(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (IOException | org.springframework.http.converter.HttpMessageNotReadableException malformed) { throw invalid(); }
        require(data!=null && data.keySet().equals(Set.of("approvalDigest","expectedRevision","accepted")));
        String digest=TeamRequests.text(data,"approvalDigest");
        require(digest.matches("[0-9a-f]{64}") && data.get("accepted") instanceof Boolean);
        return ok(service.write(scope,agentId,approvalId,key,digest,TeamRequests.decimal(data,"expectedRevision"),(Boolean)data.get("accepted")));
    }
    private static ResponseEntity<?> ok(Object data) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL,"private, no-store").body(JsonResult.success(data));
    }
    @ExceptionHandler(TeamFailure.class)
    public ResponseEntity<?> failure(TeamFailure failure) {
        return ResponseEntity.status(failure.status()).header(HttpHeaders.CACHE_CONTROL,"private, no-store")
                .body(JsonResult.failure(failure.code(),failure.code()));
    }
    @ExceptionHandler({TaskBillingException.class,org.springframework.dao.DuplicateKeyException.class})
    public ResponseEntity<?> conflict(RuntimeException ignored) { return failure(new TeamFailure("SUPPLY_CONFLICT")); }
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<?> unavailableSupply(RuntimeException ignored) { return failure(unavailable()); }
}
