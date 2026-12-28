package cn.jia.agent.api;

import cn.jia.core.entity.JsonRequest;
import cn.jia.agent.service.impl.team.core.TeamFailure;
import cn.jia.agent.service.impl.team.core.TeamJson;
import cn.jia.agent.service.impl.team.nativeexec.TeamNativeService;
import java.util.Map;
import java.util.Collections;

import cn.jia.agent.security.AgentRuntimeAuthentication;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import cn.jia.core.security.AllowSensitiveOutput;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Native runtime only. A lease token never passes through browser, ordinary workspace or WS routes. */
@RestController
@RequestMapping("/internal/agent/executions")
public final class PersonalWorkspaceConversationRuntimeController {
    private static final String CACHE_CONTROL = "private, no-store";
    private static final Set<String> FENCE_FIELDS=Set.of("version","token");
    private static final ObjectMapper STRICT_JSON=JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final PersonalWorkspaceExecutionService executions;

    private final AgentRuntimeAuthenticationService runtimeAuthentication;
    public PersonalWorkspaceConversationRuntimeController(PersonalWorkspaceExecutionService executions,
            AgentRuntimeAuthenticationService runtimeAuthentication) {
        this.executions=Objects.requireNonNull(executions,"executions");
        this.runtimeAuthentication=Objects.requireNonNull(runtimeAuthentication,"runtimeAuthentication");
    }

    private static final String TEAM="Team-Protocol=team-node-1", RUN="/{executionId}/runs/{runId}";
    private TeamNativeService team;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setTeamNative(TeamNativeService team) { this.team=team; }

    private AgentRuntimeAuthenticationService.Proof teamProof(HttpServletRequest request,Authentication authentication,boolean write) {
        if (team==null || request.getHeader("Origin")!=null || request.getQueryString()!=null
                || !List.of("team-node-1").equals(Collections.list(request.getHeaders("Team-Protocol")))
                || !List.of("127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(request.getRemoteAddr())) throw TeamFailure.missing();
        if (write) {
            var keys=Collections.list(request.getHeaders("Idempotency-Key"));
            if (keys.size()!=1 || !keys.getFirst().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) throw new BadRequest();
        }
        return AgentRuntimeAuthenticationService.requireProof(authentication);
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> teamBody(HttpServletRequest request,boolean manifest) throws IOException {
        byte[] bytes=cn.jia.core.config.ApiJsonInput.readData(request,131072,false);
        String raw=new String(bytes,StandardCharsets.UTF_8);
        if (!manifest) return TeamJson.object(raw);
        // Schema 2 includes a mandatory literal null for data. No other null is valid.
        try {
            Map<String,Object> value=TeamJson.read(raw,Map.class);
            if (value==null) throw new BadRequest();
            return value;
        } catch (TeamFailure invalid) { throw new BadRequest(); }
    }
    @GetMapping(headers=TEAM,value="/commands",produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<ConversationQueue>> teamCommands(HttpServletRequest request,Authentication auth) {
        var proof=teamProof(request,auth,false);
        if (!"GET".equals(request.getMethod())) throw TeamFailure.missing();
        var values=Collections.list(request.getHeaders("Team-Templates"));
        String templates=values.size()==1?values.getFirst():null;
        return cn.jia.core.config.ApiJsonResponses.success(ok(new ConversationQueue(team.commands(proof,templates))));
    }
    @PostMapping(headers=TEAM,value={RUN+"/lease",RUN+"/lease/renew",RUN+"/inputs",RUN+"/failure",
            RUN+"/team/context",RUN+"/team/admission",RUN+"/team/consume",RUN+"/team/receipt",RUN+"/result-commits/{manifestId}"},
            consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<Object>> teamExecution(@PathVariable String executionId,@PathVariable String runId,
            @PathVariable(required=false) String manifestId,HttpServletRequest request,Authentication auth) throws IOException {
        String uri=request.getRequestURI();
        String action=manifestId==null?uri.substring(uri.lastIndexOf('/')+1):"commit";
        var proof=teamProof(request,auth,!"receipt".equals(action));
        return cn.jia.core.config.ApiJsonResponses.success(ok(team.post(proof,executionId,runId,action,manifestId,teamBody(request,manifestId!=null))));
    }
    @PostMapping(headers=TEAM,value=RUN+"/inputs/{inputRef}/content",consumes=MediaType.APPLICATION_JSON_VALUE)
    public void teamContent(@PathVariable String executionId,@PathVariable String runId,@PathVariable String inputRef,
            HttpServletRequest request,Authentication auth,jakarta.servlet.http.HttpServletResponse response) throws IOException {
        var proof=teamProof(request,auth,false);
        byte[] content=team.content(proof,executionId,runId,inputRef,teamBody(request,false));
        response.setHeader(HttpHeaders.CACHE_CONTROL,CACHE_CONTROL);
        response.setHeader("X-Content-Type-Options","nosniff");
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setContentLength(content.length);
        response.getOutputStream().write(content);
    }
    @PostMapping(headers=TEAM,value=RUN+"/outputs/{outputId}/content",consumes=MediaType.MULTIPART_FORM_DATA_VALUE,
            produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<Map<String,String>>> teamUpload(@PathVariable String executionId,
            @PathVariable String runId,@PathVariable String outputId,org.springframework.web.multipart.MultipartHttpServletRequest request,
            Authentication auth) throws IOException {
        var proof=teamProof(request,auth,true);
        if (!request.getParameterMap().keySet().equals(Set.of("version","token","sha256","byteLength"))
                || request.getParameterMap().values().stream().anyMatch(v->v.length!=1)
                || !request.getFileMap().keySet().equals(Set.of("file")) || request.getFiles("file").size()!=1) throw new BadRequest();
        var file=request.getFile("file");
        if (file==null || file.isEmpty() || file.getSize()>32768 || !Long.toString(file.getSize()).equals(request.getParameter("byteLength")))
            throw new BadRequest();
        Map<String,Object> fence=Map.of("version",request.getParameter("version"),"token",request.getParameter("token"));
        return cn.jia.core.config.ApiJsonResponses.success(created(team.upload(proof,executionId,runId,outputId,fence,
                file.getOriginalFilename(),file.getContentType(),file.getBytes(),request.getParameter("sha256"))));
    }
    @ExceptionHandler(TeamFailure.class)
    public ResponseEntity<cn.jia.core.entity.JsonResult<Void>> teamError(TeamFailure failure) {
        return error(HttpStatus.valueOf(failure.status()),failure.status()==409?"STALE_EXECUTION":failure.code());
    }

    @GetMapping(headers="!Team-Protocol",value="/commands",produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<ConversationQueue>> commands(HttpServletRequest request,Authentication authentication) {
        noQuery(request);
        var queue=new ConversationQueue(executions.runtimeConversationCommandViews(scope(authentication),16).stream()
                .map(value->value instanceof cn.jia.agent.service.SkillExecutionService.Command skill?SkillCommandResponse.from(skill):value).toList());
        return cn.jia.core.config.ApiJsonResponses.success(ok(runtimeAuthentication.withNativeFence(authentication,()->queue)));
    }

    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/lease",consumes=MediaType.APPLICATION_JSON_VALUE,
            produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<LeaseResponse>> claim(@PathVariable String executionId,
            @PathVariable String runId,@RequestBody JsonRequest<ClaimRequest> protocolRequest,HttpServletRequest request,
            Authentication authentication) {
        ClaimRequest claim = protocolRequest == null ? null : protocolRequest.data();
        noQuery(request);
        if (claim==null || claim.commandId()==null || claim.messageId()==null) throw new BadRequest();
        return cn.jia.core.config.ApiJsonResponses.success(ok(runtimeAuthentication.withNativeFence(authentication, () ->
                executions.claimConversationStart(scope(authentication),executionId,runId,claim.commandId(),claim.messageId()))), LeaseResponse::from);
    }

    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/lease/renew",consumes=MediaType.APPLICATION_JSON_VALUE,
            produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<LeaseResponse>> renew(@PathVariable String executionId,
            @PathVariable String runId,@RequestBody JsonRequest<FenceRequest> protocolRequest,HttpServletRequest servletRequest,
            Authentication authentication) {
        FenceRequest request = protocolRequest == null ? null : protocolRequest.data();
        noQuery(servletRequest);
        return cn.jia.core.config.ApiJsonResponses.success(ok(runtimeAuthentication.withNativeFence(authentication, () ->
                executions.renewConversationLease(scope(authentication),executionId,runId,fence(request)))), LeaseResponse::from);
    }

    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/inputs",consumes=MediaType.APPLICATION_JSON_VALUE,
            produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<InputsResponse>> inputs(
            @PathVariable String executionId,@PathVariable String runId,@RequestBody JsonRequest<FenceRequest> protocolRequest,
            HttpServletRequest request,Authentication authentication) {
        FenceRequest fence = protocolRequest == null ? null : protocolRequest.data();
        noQuery(request);
        var inputs=skillCall(()->skills().inputs(scope(authentication),executionId,runId,fence(fence)));
        return cn.jia.core.config.ApiJsonResponses.success(ok(runtimeAuthentication.withNativeFence(authentication,()->inputs)), InputsResponse::from);
    }

    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/inputs/{inputRef}/content",
            consumes=MediaType.APPLICATION_JSON_VALUE)
    public void inputContent(@PathVariable String executionId,@PathVariable String runId,
            @PathVariable String inputRef,@RequestBody cn.jia.core.entity.JsonRequest<FenceRequest> protocolRequest,
            HttpServletRequest request,Authentication authentication,jakarta.servlet.http.HttpServletResponse response) throws IOException {
        FenceRequest fence=protocolRequest==null?null:protocolRequest.data();
        noQuery(request);
        try(var content=skillCall(()->skills().inputContent(scope(authentication),executionId,runId,inputRef,fence(fence)))) {
            runtimeAuthentication.withNativeFence(authentication,()->true);
            response.setHeader(HttpHeaders.CACHE_CONTROL,CACHE_CONTROL);
            response.setHeader("X-Content-Type-Options","nosniff");
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=reference.bin");
            response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            response.setContentLengthLong(content.byteLength());
            content.content().transferTo(response.getOutputStream());
        }
    }

    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/outputs/{outputId}/content",
            consumes=MediaType.MULTIPART_FORM_DATA_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<NativeOutputWire.StagedOutputResponse>> stage(@PathVariable String executionId,
            @PathVariable String runId,@PathVariable String outputId,@RequestParam("file") MultipartFile file,
            @RequestParam("version") String version,@RequestParam("token") String token,
            @RequestParam("sha256") String sha256,@RequestParam("byteLength") String length,
            HttpServletRequest request,Authentication authentication) throws IOException {
        noQueryString(request);
        if(!request.getParameterMap().keySet().equals(Set.of("version","token","sha256","byteLength")))throw new BadRequest();
        var fence=fence(version,token);
        if (file==null || sha256==null || !sha256.matches("[0-9a-f]{64}")
                || length==null || !length.matches("0|[1-9][0-9]*")) throw new BadRequest();
        if (!length.equals(Long.toString(file.getSize()))) throw new BadRequest();
        return cn.jia.core.config.ApiJsonResponses.success(created(executions.stageConversationOutputStream(
                scope(authentication),executionId,runId,fence,outputId,file.getOriginalFilename(),file.getContentType(),
                file::getInputStream,file.getSize(),sha256)), NativeOutputWire.StagedOutputResponse::from);
    }

    private cn.jia.agent.service.SkillExecutionService skills() {
        if(!(executions instanceof cn.jia.agent.service.SkillExecutionService skills))throw new IllegalStateException("Skill bridge unavailable");return skills;
    }
    private <T> T skillCall(java.util.function.Supplier<T> call) {
        try {return call.get();}catch(PersonalWorkspaceExecutionService.Failure failure){throw new ControlledStartFailure(failure);}
    }
    private static <T> T skillBody(String raw,Set<String> required,Class<T> type) {
        try {
            JsonNode body=STRICT_JSON.readTree(raw);
            if(type==cn.jia.agent.service.SkillExecutionService.EffectResult.class && body!=null && body.has("resumeAfterSeconds")) {
                if(!body.get("resumeAfterSeconds").isIntegralNumber() || !body.get("resumeAfterSeconds").canConvertToInt())throw new BadRequest();
                required=new java.util.HashSet<>(required);
                required.add("resumeAfterSeconds");
            }
            if(body==null||!body.isObject()||!fields(body).equals(required))throw new BadRequest();
            if(body.has("fence")) {
                var fence=body.get("fence");if(fence==null||!fence.isObject()||!fields(fence).equals(FENCE_FIELDS)
                    ||!text(fence.get("version"))||!text(fence.get("token")))throw new BadRequest();
                var trustedFence=fence(fence.get("version").textValue(),fence.get("token").textValue());
                // Explicit wire-to-domain projection; the service still owns a Java long fence.
                ((tools.jackson.databind.node.ObjectNode) fence).put("version",trustedFence.version());
            }
            var projected=(tools.jackson.databind.node.ObjectNode)body;
            for(var entry:java.util.Map.of("snapshotSha256","snapshotDigest","effectSha256","effectDigest","resultSha256","resultDigest").entrySet()) {
                if(!projected.has(entry.getKey()))continue;
                JsonNode value=projected.remove(entry.getKey());
                if(!("resultSha256".equals(entry.getKey()) && value.isNull())
                        && (!text(value)||!value.textValue().matches("[a-f0-9]{64}")))throw new BadRequest();
                projected.set(entry.getValue(),value);
            }
            if(projected.has("artifacts")) {
                var artifacts=projected.get("artifacts");if(!artifacts.isArray())throw new BadRequest();
                for(var artifact:artifacts) {
                    if(!artifact.isObject()||!fields(artifact).equals(Set.of("outputId","sha256","byteLength"))
                            ||!text(artifact.get("byteLength")))throw new BadRequest();
                    ((tools.jackson.databind.node.ObjectNode)artifact).put("byteLength",decimalLength(artifact.get("byteLength").textValue()));
                }
            }
            return STRICT_JSON.treeToValue(projected,type);
        }catch(RuntimeException invalid){throw new BadRequest();}
    }
    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/activity",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<Boolean>> activity(@PathVariable String executionId,@PathVariable String runId,@cn.jia.core.annotation.ApiJsonData @RequestBody String raw,HttpServletRequest request,Authentication authentication){
        noQuery(request);var a=skillBody(raw,Set.of("snapshotSha256","fence","sequence","waiting"),cn.jia.agent.service.SkillExecutionService.Activity.class);
        return cn.jia.core.config.ApiJsonResponses.success(ok(skillCall(()->runtimeAuthentication.withNativeFence(authentication,()->skills().observeActivity(scope(authentication),executionId,runId,a)))));
    }
    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/effects/{effectId}/start",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<EffectReceiptResponse>> skillEffectStart(
            @PathVariable String executionId,@PathVariable String runId,@PathVariable String effectId,@cn.jia.core.annotation.ApiJsonData @RequestBody String raw,HttpServletRequest request,Authentication authentication) {
        noQuery(request);var command=skillBody(raw,Set.of("executionId","snapshotSha256","fence","effectSha256","providerBindingRevision"),cn.jia.agent.service.SkillExecutionService.EffectStart.class);
        return cn.jia.core.config.ApiJsonResponses.success(ok(skillCall(()->runtimeAuthentication.withNativeFence(authentication,()->skills().startEffect(scope(authentication),executionId,runId,effectId,command)))), EffectReceiptResponse::from);
    }
    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/effects/{effectId}/result",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<EffectReceiptResponse>> skillEffectResult(
            @PathVariable String executionId,@PathVariable String runId,@PathVariable String effectId,@cn.jia.core.annotation.ApiJsonData @RequestBody String raw,HttpServletRequest request,Authentication authentication) {
        noQuery(request);var command=skillBody(raw,Set.of("executionId","snapshotSha256","fence","effectSha256","providerBindingRevision","status","providerRequestId","resultSha256"),cn.jia.agent.service.SkillExecutionService.EffectResult.class);
        return cn.jia.core.config.ApiJsonResponses.success(ok(skillCall(()->runtimeAuthentication.withNativeFence(authentication,()->skills().recordEffect(scope(authentication),executionId,runId,effectId,command)))), EffectReceiptResponse::from);
    }
    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/resume",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<ResumeResponse>> skillResume(
            @PathVariable String executionId,@PathVariable String runId,@cn.jia.core.annotation.ApiJsonData @RequestBody String raw,HttpServletRequest request,Authentication authentication) {
        noQuery(request);var command=skillBody(raw,Set.of("executionId","snapshotSha256"),cn.jia.agent.service.SkillExecutionService.Resume.class);
        return cn.jia.core.config.ApiJsonResponses.success(ok(skillCall(()->runtimeAuthentication.withNativeFence(authentication,()->skills().resume(scope(authentication),executionId,runId,command)))), ResumeResponse::from);
    }
    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/result-commits/{manifestId}",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<ResultReceiptResponse>> skillResultCommit(
            @PathVariable String executionId,@PathVariable String runId,@PathVariable String manifestId,@cn.jia.core.annotation.ApiJsonData @RequestBody String raw,HttpServletRequest request,Authentication authentication) {
        noQuery(request);var command=skillBody(raw,Set.of("fence","snapshotSha256","data","artifacts","inputReceipts","effectDependencies"),cn.jia.agent.service.SkillExecutionService.ResultCommit.class);
        return cn.jia.core.config.ApiJsonResponses.success(ok(skillCall(()->skills().commitResult(scope(authentication),executionId,runId,manifestId,command))), ResultReceiptResponse::from);
    }

    @PostMapping(headers="!Team-Protocol",value="/{executionId}/runs/{runId}/failure",consumes=MediaType.APPLICATION_JSON_VALUE,
            produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<cn.jia.core.entity.JsonResult<PersonalWorkspaceExecutionService.RuntimeFailure>> failure(@PathVariable String executionId,
            @PathVariable String runId,@RequestBody JsonRequest<FailRequest> protocolRequest,HttpServletRequest request,
            Authentication authentication) {
        FailRequest body = protocolRequest == null ? null : protocolRequest.data();
        noQuery(request);
        if (body==null || body.code()==null) throw new BadRequest();
        return cn.jia.core.config.ApiJsonResponses.success(ok(runtimeAuthentication.withNativeFence(authentication, () ->
                executions.failConversation(scope(authentication),executionId,runId,fence(body.fence()),body.code()))));
    }

    @ExceptionHandler(ControlledStartFailure.class)
    public ResponseEntity<cn.jia.core.entity.JsonResult<Void>> controlledUnavailable(ControlledStartFailure wrapped) {
        return switch (wrapped.failure.getReason()) {
            case BAD_REQUEST -> error(HttpStatus.BAD_REQUEST,"BAD_REQUEST");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND,"CONVERSATION_EXECUTION_UNAVAILABLE");
            case TASK_CONFLICT, IDEMPOTENCY_CONFLICT, GRANT_CHANGED, GRANT_REVOKED,
                    OUTPUT_CONFLICT, OUTPUT_MISSING -> error(HttpStatus.CONFLICT,
                            "CONVERSATION_EXECUTION_CONFLICT");
            case CAPABILITY_UNAVAILABLE, STORAGE_UNAVAILABLE -> error(HttpStatus.SERVICE_UNAVAILABLE,
                            "CONVERSATION_EXECUTION_UNAVAILABLE");
        };
    }
    /** Preserve the pre-v2 runtime error contract for every existing endpoint. */
    @ExceptionHandler(PersonalWorkspaceExecutionService.Failure.class)
    public ResponseEntity<cn.jia.core.entity.JsonResult<Void>> unavailable(PersonalWorkspaceExecutionService.Failure ignored) {
        return error(HttpStatus.NOT_FOUND,"CONVERSATION_EXECUTION_UNAVAILABLE");
    }
    @ExceptionHandler({BadRequest.class,IllegalArgumentException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class})
    public ResponseEntity<cn.jia.core.entity.JsonResult<Void>> malformed(Exception ignored) { return error(HttpStatus.BAD_REQUEST,"BAD_REQUEST"); }
    @ExceptionHandler(IOException.class)
    public ResponseEntity<cn.jia.core.entity.JsonResult<Void>> transferFailed(IOException failure,jakarta.servlet.http.HttpServletResponse response) {
        if(response.isCommitted()) {
            org.slf4j.LoggerFactory.getLogger(PersonalWorkspaceConversationRuntimeController.class)
                    .warn("Runtime file transfer interrupted: {}",failure.getClass().getSimpleName());
            return null;
        }
        response.reset();
        return error(HttpStatus.SERVICE_UNAVAILABLE,"CONVERSATION_EXECUTION_UNAVAILABLE");
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<cn.jia.core.entity.JsonResult<Void>> unexpected(Exception ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE,"CONVERSATION_EXECUTION_UNAVAILABLE");
    }

    private static boolean text(JsonNode value) { return value!=null && value.isTextual(); }
    private static Set<String> fields(JsonNode value) {
        Set<String> result=new HashSet<>();value.propertyNames().forEach(result::add);return result;
    }

    private static PersonalWorkspaceExecutionService.RuntimeScope scope(Authentication authentication) {
        if (!(authentication instanceof AgentRuntimeAuthentication runtime) || !runtime.isAuthenticated())
            throw new BadRequest();
        var trusted=runtime.getPrincipal();
        return new PersonalWorkspaceExecutionService.RuntimeScope(trusted.tenantId(),trusted.clientId(),
                trusted.ownerJiacn(),trusted.agentId(),trusted.runtimeInstanceId());
    }
    private static PersonalWorkspaceExecutionService.ConversationFence fence(FenceRequest value) {
        if (value==null) throw new BadRequest();
        return fence(value.version(),value.token());
    }
    private static PersonalWorkspaceExecutionService.ConversationFence fence(String version,String token) {
        if (version==null || !version.matches("[1-9][0-9]{0,18}") || token==null
                || !token.matches("[0-9a-fA-F-]{36}")) throw new BadRequest();
        try { return new PersonalWorkspaceExecutionService.ConversationFence(Long.parseLong(version),token); }
        catch (NumberFormatException bad) { throw new BadRequest(); }
    }

    private static void noQuery(HttpServletRequest request) {
        if (request.getParameterMap()!=null && !request.getParameterMap().isEmpty()) throw new BadRequest();
    }
    private static void noQueryString(HttpServletRequest request) {
        if (request.getQueryString()!=null && !request.getQueryString().isEmpty()) throw new BadRequest();
    }
    private static <T> ResponseEntity<T> ok(T body) { return ResponseEntity.ok()
            .header(HttpHeaders.CACHE_CONTROL,CACHE_CONTROL).header("X-Content-Type-Options","nosniff")
            .contentType(MediaType.APPLICATION_JSON).body(body); }
    private static <T> ResponseEntity<T> created(T body) { return ResponseEntity.status(HttpStatus.CREATED)
            .header(HttpHeaders.CACHE_CONTROL,CACHE_CONTROL).header("X-Content-Type-Options","nosniff")
            .contentType(MediaType.APPLICATION_JSON).body(body); }
    private static ResponseEntity<cn.jia.core.entity.JsonResult<Void>> error(HttpStatus status,String code) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL,CACHE_CONTROL)
                .contentType(new MediaType(MediaType.APPLICATION_JSON,StandardCharsets.UTF_8))
                .body(cn.jia.core.entity.JsonResult.<Void>failure(code,"Native conversation execution unavailable"));
    }
    public record ConversationQueue(List<?> items) { }
    private static long decimalLength(String value) {
        if(value==null||!value.matches("0|[1-9][0-9]{0,18}"))throw new BadRequest();
        try{return Long.parseLong(value);}catch(NumberFormatException invalid){throw new BadRequest();}
    }
    public record EffectReceiptResponse(int schemaVersion,String disposition,String status,String providerRequestId,String resultSha256) {
        static EffectReceiptResponse from(cn.jia.agent.service.SkillExecutionService.EffectReceipt value) {
            return new EffectReceiptResponse(value.schemaVersion(),value.disposition(),value.status(),value.providerRequestId(),value.resultDigest());
        }
    }
    public record ResultReceiptResponse(String manifestId,String state,String phase,String resultSha256) {
        static ResultReceiptResponse from(cn.jia.agent.service.SkillExecutionService.ResultReceipt value) {
            return new ResultReceiptResponse(value.manifestId(),value.state(),value.phase(),value.resultDigest());
        }
    }
    public record SkillCommandResponse(int executionProtocolVersion,String executionId,String runId,
            cn.jia.agent.service.SkillExecutionService.ScopeView scope,String commandId,String messageId,List<cn.jia.agent.service.SkillExecutionService.AuthorizedSkill> skills,
            String snapshotSha256,java.util.Map<String,Object> parameters,String instruction,List<String> inputRefs,java.util.Map<String,Object> outputs,String toolPolicyRef,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String usageMode,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String captureProtocol) {
        static SkillCommandResponse from(cn.jia.agent.service.SkillExecutionService.Command value) {
            return new SkillCommandResponse(value.executionProtocolVersion(),value.executionId(),value.runId(),
                    value.scope(),value.commandId(),value.messageId(),value.skills(),
                    value.snapshotDigest(),value.parameters(),value.instruction(),value.inputRefs(),value.outputs(),value.toolPolicyRef(),value.usageMode(),value.captureProtocol());
        }
    }
    public record ClaimRequest(String commandId,String messageId) { }
    public record FenceRequest(String version,String token) { }
    public record LeaseResponse(String executionId,String version,String token,long expiresAt) {
        static LeaseResponse from(PersonalWorkspaceExecutionService.ConversationLease lease) {
            return new LeaseResponse(lease.executionId(),Long.toString(lease.version()),lease.token(),lease.expiresAt());
        }
    }
    public record InputsResponse(int schemaVersion,String executionId,String leaseVersion,String snapshotSha256,
            boolean noReferencedMaterials,List<java.util.Map<String,Object>> inputs) {
        static InputsResponse from(cn.jia.agent.service.SkillExecutionService.Inputs value) {
            return new InputsResponse(value.schemaVersion(),value.executionId(),Long.toString(value.leaseVersion()),
                    value.snapshotDigest(),value.noReferencedMaterials(),value.inputs().stream().map(input->{
                        var wire=new java.util.LinkedHashMap<String,Object>(input);
                        Object length=wire.get("byteLength");
                        if(length instanceof Long || length instanceof Integer) wire.put("byteLength",Long.toString(((Number)length).longValue()));
                        else if(!(length instanceof String text)||!text.matches("0|[1-9][0-9]*"))throw new IllegalStateException("Invalid private input length");
                        return java.util.Map.copyOf(wire);
                    }).toList());
        }
    }
    public record ResumeResponse(LeaseResponse lease,String phase,List<String> allowedWork,java.util.Map<String,Object> resultManifest,java.util.Map<String,Object> effects,String turnFailureCode) {
        static ResumeResponse from(cn.jia.agent.service.SkillExecutionService.ResumeReceipt value) {
            return new ResumeResponse(value.lease()==null?null:LeaseResponse.from(value.lease()),
                    value.phase(),value.allowedWork(),value.resultManifest(),value.effects().entrySet().stream().collect(java.util.stream.Collectors.toMap(java.util.Map.Entry::getKey,entry->{
                        var effect=new java.util.LinkedHashMap<String,Object>();
                        effect.putAll((java.util.Map<String,Object>)entry.getValue());
                        effect.put("effectSha256",effect.remove("effectDigest"));effect.put("resultSha256",effect.remove("resultDigest"));
                        return effect;
                    })),value.turnFailureCode());
        }
    }
    public record FailRequest(FenceRequest fence,String code) { }
    private static final class BadRequest extends RuntimeException { }
    private static final class ControlledStartFailure extends RuntimeException {
        private final PersonalWorkspaceExecutionService.Failure failure;
        private ControlledStartFailure(PersonalWorkspaceExecutionService.Failure failure) {
            super(failure);this.failure=failure;
        }
    }
}
