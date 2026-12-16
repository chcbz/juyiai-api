package cn.jia.chat.api;

import cn.jia.chat.service.*;
import cn.jia.chat.service.ChatPrivateInbox.*;
import cn.jia.core.context.EsContextHolder;
import cn.jia.core.entity.JsonRequest;
import cn.jia.core.entity.JsonResult;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/chat/private")
@ConditionalOnProperty(name="chat.private-inbox.enabled",havingValue="true")
public class ChatPrivateInboxController {
    private final ChatPrivateInbox inbox;
    private final TenantScopeResolver tenants;
    private final HumanSenderIdentityResolver identities;
    public ChatPrivateInboxController(ChatPrivateInbox inbox,TenantScopeResolver tenants,HumanSenderIdentityResolver identities) {
        this.inbox=inbox;this.tenants=tenants;this.identities=identities;
    }
    private Scope scope(Authentication authentication) {
        try {
            String tenant=tenants.resolve(authentication);
            var sender=identities.resolve(EsContextHolder.getContext());
            if(!ServerResolvedSender.USER_TYPE.equals(sender.type()) || !valid(tenant,50)
                    || !valid(sender.jiacn(),50) || !valid(sender.clientId(),50))throw new Unavailable();
            return new Scope(tenant,sender.jiacn(),sender.clientId());
        } catch(RuntimeException denied){throw new Unavailable();}
    }
    private static boolean valid(String v,int length){return v!=null && !v.isBlank() && v.equals(v.strip()) && v.length()<=length;}
    private static long number(Object value,boolean zero) {
        if(!(value instanceof String s) || !s.matches(zero?"0|[1-9][0-9]{0,18}":"[1-9][0-9]{0,18}"))throw new Invalid();
        try{return Long.parseLong(s);}catch(NumberFormatException overflow){throw new Invalid();}
    }
    private static <T> ResponseEntity<JsonResult<T>> ok(T value){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(JsonResult.success(value));
    }
    @GetMapping("/inbox")
    public ResponseEntity<JsonResult<Snapshot>> snapshot(Authentication auth){return ok(inbox.snapshot(scope(auth)));}
    @PostMapping("/read")
    public ResponseEntity<JsonResult<Read>> read(@RequestBody JsonRequest<Map<String,Object>> request,Authentication auth){
        var data=request.data();
        if(data==null || !data.keySet().equals(Set.of("conversationId","generation","throughSequence")))throw new Invalid();
        long id=number(data.get("conversationId"),false),generation=number(data.get("generation"),false),through=number(data.get("throughSequence"),false);
        return ok(inbox.read(scope(auth),id,generation,through));
    }
    @PostMapping("/pin")
    public ResponseEntity<JsonResult<Pin>> pin(@RequestBody JsonRequest<Map<String,Object>> request,Authentication auth){
        var data=request.data();
        if(data==null || !data.keySet().equals(Set.of("agentId","pinned","expectedRevision")) || !(data.get("agentId") instanceof String agent)
                || !valid(agent,100) || !(data.get("pinned") instanceof Boolean pinned))throw new Invalid();
        long revision=number(data.get("expectedRevision"),true);
        return ok(inbox.pin(scope(auth),agent,pinned,revision));
    }
    public static class Invalid extends RuntimeException {}
    @ExceptionHandler({Invalid.class,Unavailable.class,Conflict.class})
    public ResponseEntity<JsonResult<Void>> error(RuntimeException e){
        int status=e instanceof Invalid?400:e instanceof Conflict?409:404;
        JsonResult<Void> result=JsonResult.failure(status==409?"PIN_CHANGED":status==400?"INVALID_PRIVATE_INPUT":"PRIVATE_UNAVAILABLE",status==409?"置顶状态已更新，请刷新":"请求不可用");
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
    }
}
