package cn.jia.chat.api;

import cn.jia.agent.team.*;
import cn.jia.agent.service.impl.team.core.TeamFailure;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import cn.jia.chat.service.ChatDeliveryReviewContract;
import cn.jia.chat.service.ChatDeliveryReviewContract.*;
import cn.jia.chat.service.ChatTaskDeliveryReviewService;
import cn.jia.chat.service.ChatTaskDeliveryReviewReadService;
import cn.jia.chat.service.ChatSelectedOutputFinalizationStore;
import cn.jia.chat.service.HumanSenderIdentityResolver;
import cn.jia.chat.service.ServerResolvedSender;
import cn.jia.chat.service.TenantScopeResolver;
import cn.jia.core.config.ApiJsonInput;
import cn.jia.core.context.EsContextHolder;
import cn.jia.core.entity.JsonResult;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/agent/tasks/{taskId}")
@ConditionalOnProperty(prefix = "chat.delivery-review", name = "enabled", havingValue = "true")
public final class AgentTaskDeliveryReviewController {
    private final ChatTaskDeliveryReviewService service;
    private final ChatTaskDeliveryReviewReadService reads;
    private final HumanSenderIdentityResolver identities;
    private final TenantScopeResolver tenants;
    // Derived from the ACCEPT-only schema: <=100 escaped ID units, five decimal values,
    // hash/enums/null fields and fixed JSON syntax; normalization allows one whitespace per byte.
    static final int MAX_BODY = 2 * (6 * 100 + 5 * 19 + 64 + 512) + 1;
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public AgentTaskDeliveryReviewController(ChatTaskDeliveryReviewService service, HumanSenderIdentityResolver identities, TenantScopeResolver tenants, ChatTaskDeliveryReviewReadService reads) {
        this.service = service; this.reads = reads; this.identities = identities; this.tenants = tenants;
    }
    private ObjectProvider<TeamAccess> access;
    private ObjectProvider<TeamReview> reviews;
    private FixedTenantAdmissionPolicy admission;
    @Autowired
    public void teams(ObjectProvider<TeamAccess> access,ObjectProvider<TeamReview> reviews,FixedTenantAdmissionPolicy admission) {
        this.access=access; this.reviews=reviews; this.admission=admission;
    }
    private record Team(TeamScope scope,String payer,TeamReview review) { }
    private Team team(Scope s,String task,HttpServletRequest request,Authentication auth) {
        boolean restricted=request.getAttribute("cyf.team.grey.allowedTasks")!=null;
        if (access==null && restricted) throw TeamFailure.missing();
        if (access==null) return null; // standalone single-task adapter
        var authority=access.getIfUnique();
        if (authority==null) throw TeamFailure.unavailable();
        TeamScope scope;
        try { scope=new TeamScope(s.tenantId(),s.clientId(),s.ownerJiacn(),task); }
        catch (IllegalArgumentException invalid) { throw new BadRequest(); }
        if (!authority.marked(scope)) {
            if (restricted) throw TeamFailure.missing();
            return null;
        }
        var actor=TeamChatWire.actor(auth,admission,request);
        if (!actor.ownerJiacn().equals(scope.ownerJiacn()) || !actor.clientId().equals(scope.clientId())
                || !admission.businessTenantId().equals(scope.tenantId())) throw TeamFailure.missing();
        var review=reviews.getIfUnique();
        if (review==null) throw TeamFailure.unavailable();
        return new Team(scope,actor.actorId(),review);
    }
    @ExceptionHandler(TeamPortException.class)
    public ResponseEntity<JsonResult<Void>> teamError(TeamPortException failure) {
        return error(HttpStatus.valueOf(failure.status()),failure.code());
    }
    @PostMapping(value = "/delivery-review-operations", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonResult<Receipt>> accept(@PathVariable String taskId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            HttpServletRequest request, Authentication authentication) {
        Scope scope = scope(authentication); noQuery(request);
        Team team=team(scope,taskId,request,authentication);
        if (team!=null) {
            String messageKey=TeamChatWire.key(request);
            TeamReview.Accept decision;
            try { decision=TeamChatWire.accept(JSON.readTree(ApiJsonInput.readData(request,MAX_BODY*3,true))); }
            catch (Exception malformed) { throw TeamFailure.invalid(); }
            var result=team.review().accept(team.scope(),team.payer(),messageKey,decision);
            return response(HttpStatus.OK,JsonResult.success(TeamChatWire.receipt(result,taskId,decision.deliveryId(),null)));
        }
        Accept command;
        try { command = ChatDeliveryReviewContract.parse(JSON.readTree(ApiJsonInput.readData(request, MAX_BODY, true))); }
        catch (Exception failure) { throw new BadRequest(); }
        Receipt receipt = service.accept(scope, taskId, key, command);
        if ("REJECTED".equals(receipt.state())) return response(status(receipt.errorCode()), JsonResult.failure(receipt.errorCode(), "Delivery review rejected"));
        return response("COMMITTED".equals(receipt.state()) ? HttpStatus.OK : HttpStatus.ACCEPTED, JsonResult.success(receipt));
    }
    @GetMapping(value = "/delivery-review-operations/request", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonResult<Receipt>> byKey(@PathVariable String taskId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, HttpServletRequest request, Authentication authentication) {
        noQuery(request); Scope s=scope(authentication); Team team=team(s,taskId,request,authentication);
        if (team!=null) {
            var result=team.review().receipt(team.scope(),team.payer(),TeamChatWire.key(request),null);
            return response(HttpStatus.OK,JsonResult.success(TeamChatWire.receipt(result,taskId,null,null)));
        }
        return response(HttpStatus.OK, JsonResult.success(service.byKey(s, taskId, key)));
    }
    @GetMapping(value = "/delivery-review-operations/{operationId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonResult<Receipt>> byOperation(@PathVariable String taskId, @PathVariable String operationId,
            HttpServletRequest request, Authentication authentication) {
        noQuery(request); Scope s=scope(authentication); Team team=team(s,taskId,request,authentication);
        if (team!=null) {
            if (request.getHeader("Idempotency-Key")!=null || !TeamPlan.id(operationId)) throw TeamFailure.invalid();
            var result=team.review().receipt(team.scope(),team.payer(),null,operationId);
            return response(HttpStatus.OK,JsonResult.success(TeamChatWire.receipt(result,taskId,null,operationId)));
        }
        return response(HttpStatus.OK, JsonResult.success(service.byOperation(s, taskId, operationId)));
    }
    @GetMapping(value = "/delivery-review-context", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> context(@PathVariable String taskId,
            HttpServletRequest request, Authentication authentication) {
        noQuery(request); Scope s=scope(authentication); Team team=team(s,taskId,request,authentication);
        if (team!=null) {
            var context=team.review().context(team.scope(),team.payer());
            if (context==null || !taskId.equals(context.get("taskId")) || !Integer.valueOf(3).equals(context.get("schemaVersion"))) throw TeamFailure.unavailable();
            return response(HttpStatus.OK,JsonResult.success(context));
        }
        return response(HttpStatus.OK, JsonResult.success(reads.read(s, taskId)));
    }
    @GetMapping(value="/team/deliveries/{deliveryId}/results",produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> results(@PathVariable String taskId,@PathVariable String deliveryId,
            HttpServletRequest request,Authentication authentication) {
        noQuery(request);
        var team=team(scope(authentication),taskId,request,authentication);
        if (team==null || !TeamPlan.id(deliveryId)) throw TeamFailure.missing();
        return response(HttpStatus.OK,JsonResult.success(team.review().results(team.scope(),team.payer(),deliveryId)));
    }
    @GetMapping(value = "/delivery-review-history", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonResult<ChatTaskDeliveryReviewReadService.HistoryPage>> history(@PathVariable String taskId,
            HttpServletRequest request, Authentication authentication) {
        Long before = null;
        var params = request.getParameterMap();
        if (!params.isEmpty()) {
            if (params.size() != 1 || !params.containsKey("beforeRevision") || params.get("beforeRevision").length != 1) throw new BadRequest();
            String value = params.get("beforeRevision")[0];
            if (!value.matches("[1-9][0-9]{0,18}")) throw new BadRequest();
            try { before = Long.valueOf(value); } catch (NumberFormatException invalid) { throw new BadRequest(); }
        }
        Scope s=scope(authentication);
        team(s,taskId,request,authentication);
        return response(HttpStatus.OK, JsonResult.success(reads.history(s, taskId, before)));
    }
    @ExceptionHandler(ChatSelectedOutputFinalizationStore.Missing.class)
    public ResponseEntity<JsonResult<Void>> rootMissing() { return missing(); }
    @ExceptionHandler(BadRequest.class) public ResponseEntity<JsonResult<Void>> bad() { return error(HttpStatus.BAD_REQUEST, "DELIVERY_REVIEW_BAD_REQUEST"); }
    @ExceptionHandler(Missing.class) public ResponseEntity<JsonResult<Void>> missing() { return error(HttpStatus.NOT_FOUND, "DELIVERY_REVIEW_NOT_FOUND"); }
    @ExceptionHandler(Conflict.class) public ResponseEntity<JsonResult<Void>> conflict() { return error(HttpStatus.CONFLICT, "DELIVERY_REVIEW_CONFLICT"); }
    @ExceptionHandler(IdempotencyConflict.class) public ResponseEntity<JsonResult<Void>> keyConflict() { return error(HttpStatus.CONFLICT, "DELIVERY_REVIEW_IDEMPOTENCY_CONFLICT"); }
    @ExceptionHandler({DataAccessException.class, Storage.class}) public ResponseEntity<JsonResult<Void>> storage() { return error(HttpStatus.SERVICE_UNAVAILABLE, "DELIVERY_REVIEW_STORAGE_UNAVAILABLE"); }
    @ExceptionHandler(cn.jia.agent.exception.AgentTaskCollaborationException.class)
    public ResponseEntity<JsonResult<Void>> domain(cn.jia.agent.exception.AgentTaskCollaborationException failure) {
        return switch (failure.getReason()) {
            case FORBIDDEN, NOT_FOUND -> error(HttpStatus.NOT_FOUND, "DELIVERY_REVIEW_NOT_FOUND");
            case INVALID_REQUEST -> error(HttpStatus.BAD_REQUEST, "DELIVERY_REVIEW_BAD_REQUEST");
            case VERSION_CONFLICT, INVALID_TRANSITION -> error(HttpStatus.CONFLICT, "DELIVERY_REVIEW_CONFLICT");
            default -> error(HttpStatus.SERVICE_UNAVAILABLE, "DELIVERY_REVIEW_STORAGE_UNAVAILABLE");
        };
    }
    private Scope scope(Authentication authentication) {
        String tenant = tenants.resolve(authentication);
        ServerResolvedSender sender = identities.resolve(EsContextHolder.getContext());
        if (sender == null || !ServerResolvedSender.USER_TYPE.equals(sender.type())) throw new Missing();
        return new Scope(tenant, sender.clientId(), sender.jiacn());
    }
    private static void noQuery(HttpServletRequest request) { if (request.getQueryString() != null) throw new BadRequest(); }
    private static HttpStatus status(String code) {
        return switch (code) {
            case "DELIVERY_REVIEW_FORBIDDEN" -> HttpStatus.FORBIDDEN;
            case "DELIVERY_REVIEW_NOT_FOUND" -> HttpStatus.NOT_FOUND;
            default -> HttpStatus.CONFLICT;
        };
    }
    private static ResponseEntity<JsonResult<Void>> error(HttpStatus status, String code) { return response(status, JsonResult.failure(code, "Delivery review is unavailable")); }
    private static <T> ResponseEntity<JsonResult<T>> response(HttpStatus status, JsonResult<T> body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore().cachePrivate()).header("X-Content-Type-Options", "nosniff").body(body);
    }
}
