package cn.jia.chat.api;

import cn.jia.chat.handler.dto.ChatMessageDTO;
import cn.jia.chat.service.*;
import cn.jia.core.context.EsContextHolder;
import cn.jia.core.entity.JsonRequest;
import cn.jia.core.entity.JsonResult;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** Text-only object admission. Unlike /stream this route can never create an ordinary chat. */
@RestController
@RequestMapping("/chat/private/context")
public class ChatPrivateDraftController {
    private final ChatDeliberationService service;
    private final HumanSenderIdentityResolver identities;
    private final TenantScopeResolver tenants;
    private final boolean enabled;
    public ChatPrivateDraftController(ChatDeliberationService service, HumanSenderIdentityResolver identities,
            TenantScopeResolver tenants, @Value("${chat.private-draft.enabled:false}") boolean enabled) {
        this.service=service;this.identities=identities;this.tenants=tenants;this.enabled=enabled;
    }
    public record Accepted(String requestId,String conversationId,String generation,boolean replay) {}
    private static ChatDeliberationException invalid() {
        return new ChatDeliberationException(ChatDeliberationException.Reason.INVALID_REQUEST,"Invalid draft request");
    }
    @ExceptionHandler(ChatDeliberationException.class)
    public ResponseEntity<JsonResult<Void>> failure(ChatDeliberationException error) {
        int status = switch (error.reason()) {
            case INVALID_REQUEST, INVALID_ROUTE -> 400;
            case NOT_FOUND_OR_FORBIDDEN -> 404;
            case CONFLICT -> 409;
            default -> 503;
        };
        JsonResult<Void> result = JsonResult.failure(switch (status) {
            case 400 -> "INVALID_DRAFT_INPUT";
            case 404 -> "DRAFT_UNAVAILABLE";
            case 409 -> "DRAFT_CONFLICT";
            default -> "DRAFT_STATUS_UNKNOWN";
        }, "未能核对本次草稿密议");
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping
    public ResponseEntity<JsonResult<Accepted>> submit(@RequestBody JsonRequest<Map<String,Object>> request,
            @RequestHeader("Idempotency-Key") String key,Authentication auth) {
        if(!enabled)throw new ChatDeliberationException(ChatDeliberationException.Reason.NOT_FOUND_OR_FORBIDDEN,"Unavailable");
        var data=request.data();
        if(data==null || !data.keySet().equals(Set.of("requestId","agentId","conversationId","content","contextRef","intent"))
                || key==null || !key.equals(data.get("requestId")) || !key.matches("[A-Za-z0-9_-]{16,100}")
                || !(data.get("agentId") instanceof String agent) || !(data.get("content") instanceof String text)
                || !(data.get("contextRef") instanceof Map<?,?> ref) || !ref.keySet().equals(Set.of("kind","objectId","version","draftSha"))
                || !"TOOL_DRAFT".equals(ref.get("kind")) || !(data.get("intent") instanceof Map<?,?> intent)
                || data.get("conversationId")!=null && !(data.get("conversationId") instanceof String id && id.matches("[1-9][0-9]{0,18}")))throw invalid();
        var draft=new LinkedHashMap<String,Object>();
        draft.put("code",ref.get("objectId"));draft.put("revision",ref.get("version"));draft.put("draftSha",ref.get("draftSha"));
        if(intent.equals(Map.of("kind","DISCUSS")))draft.put("intent","DISCUSS");
        else if(intent.keySet().equals(Set.of("kind","description")) && "EDIT_DESCRIPTION".equals(intent.get("kind"))
                && intent.get("description") instanceof String description && text.equals("将草稿简介修改为："+description)) {
            draft.put("intent","EDIT_DESCRIPTION");draft.put("description",description);
        } else throw invalid();
        var input=new ChatMessageDTO();input.setRequestId(key);input.setTargetAgentId(agent);input.setContent(text);
        input.setConversationType("juyiting");input.setConversationScopeType("private");input.setMaterialRefs(List.of());
        input.setConversationId((String)data.get("conversationId"));
        var result=service.admitDraft(tenants.resolve(auth),identities.resolve(EsContextHolder.getContext()),input,draft).admission();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(JsonResult.success(new Accepted(result.requestId(),
                result.conversationId(),Long.toString(result.conversationGeneration()),result.replay())));
    }
    // Read access stays available when new admissions are disabled.
    @GetMapping
    public ResponseEntity<JsonResult<ChatDeliberationService.DraftReply>> read(@RequestParam("requestId") String requestId,
            @RequestParam("agentId") String agent,@RequestParam("objectId") String code, Authentication auth) {
        var result=service.draftReply(tenants.resolve(auth),identities.resolve(EsContextHolder.getContext()),agent,code,requestId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(JsonResult.success(result));
    }
}
