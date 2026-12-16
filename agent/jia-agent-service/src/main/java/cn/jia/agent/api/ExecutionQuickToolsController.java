package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.service.*;
import cn.jia.agent.position.PositionSkillService;
import cn.jia.core.entity.JsonRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.security.SecureRandom;
import tools.jackson.databind.json.JsonMapper;
import static cn.jia.agent.position.PositionSkillException.require;

@RestController
@RequestMapping("/internal/agent/executions/{e}/runs/{r}/business/quick-tools")
public final class ExecutionQuickToolsController extends RunningExecutionEndpoint {
    private final QuickToolMapper tools;
    private final QuickToolWeChatCode wechat;
    private final ToolMakerInstallation makers;
    private final QuickToolLifecycle lifecycle;
    @org.springframework.beans.factory.annotation.Value("${jia.agent.quick-tools.task-orders-enabled:false}") private boolean taskOrders;
    private final PrivateToolCallReceipts receipts;

    private static final SecureRandom RANDOM=new SecureRandom();
    ExecutionQuickToolsController(SkillExecutionService executions,QuickToolMapper tools,ToolMakerInstallation makers,PrivateToolCallReceipts receipts,QuickToolWeChatCode wechat,QuickToolLifecycle lifecycle){super(executions);this.lifecycle=lifecycle;this.wechat=wechat;this.tools=tools;this.makers=makers;this.receipts=receipts;}
    public record Input(Map<String,Object> payload,String snapshotSha256,Fence fence) implements BoundInput {}
    @PostMapping("/{verb:lookup|commit|receipt}") public ResponseEntity<?> invoke(@PathVariable String e,@PathVariable String r,@PathVariable String verb,@RequestBody JsonRequest<Input> request,Authentication auth){
        var c=call(auth,e,r,request);var p=c.input().payload();require(p!=null,400,"INVALID_TOOL_INPUT");
        boolean qr=verb.equals("lookup") && p.keySet().equals(Set.of("code","format")) && "wxacode".equals(p.get("format"));
        Object result=executions.withRunningSkills(c.actor(),e,r,c.fence(),c.snapshot(),(SkillExecutionService.DraftOperation<Object>)(grant,limit)->{
            var a=grant.subject();require(grant.privateConversation() && a.ownerJiacn().equals(a.executorOwnerJiacn()),403,"PRIVATE_OWNER_REQUIRED");
            var rows=ExecutionSkillSelection.bound(c,grant.selections(),receipts);require(rows.size()==1 && !Boolean.FALSE.equals(rows.getFirst().get("domainApi")) && rows.getFirst().get("skill") instanceof Map,403,"TOOL_MAKER_REQUIRED");
            makers.verify(new SkillCapabilityLookup.Scope(a.tenantId(),a.clientId(),a.ownerJiacn(),a.agentId()),grant.installation(),grant.host(),(Map<?,?>)rows.getFirst().get("skill"));
            var owner=new QuickToolMapper.Owner(a.tenantId(),a.clientId(),a.ownerJiacn());
            if(limit!=null)return restricted(c,owner,limit,verb,p);
            if(verb.equals("lookup")){
                if(qr){var row=tools.owned(owner,code(p));require(row!=null && row.published(),404,"PUBLISHED_TOOL_REQUIRED");return row.code();}
                if(p.equals(Map.of("format","capabilities")))return QuickToolContract.describe(taskOrders,lifecycle.directOperations(),lifecycle.directFileOperations());
                if(p.isEmpty())return tools.mine(owner);
                require(p.keySet().equals(Set.of("code")),400,"INVALID_TOOL_INPUT");var row=tools.owned(owner,code(p));require(row!=null,404,"TOOL_NOT_FOUND");return row;
            }
            var hash=PositionSkillService.hash(SkillCanonicalJson.write(Map.of("resource","quick-tools","input",p,"snapshot",c.snapshot())));var k=receiptKey(c,"domain-"+hash);
            if(verb.equals("receipt")){var old=receipts.find(k);require(old!=null,404,"DOMAIN_RECEIPT_NOT_FOUND");return PrivateToolCallReceipts.replay(old,"quick-tools",hash);}
            return receipts.apply(k,"quick-tools",hash,()->change(owner,p));
        });
        return ok(qr?wechat.image((String)result):result);
    }
    // Re-read the exact owner row under the current execution transaction. A receipt replay
    // deliberately precedes the old-version check: our own successful write advanced it.
    private QuickToolMapper.Draft current(QuickToolMapper.Owner owner,SkillExecutionService.DraftLimit limit){
        var row=tools.lockOwnedDraft(owner,limit.code());
        require(row!=null && limit.code().equals(row.code()) && row.revision()==limit.revision()
                && limit.draftSha().equals(PublishedToolOrders.draftSha(row.code(),row.revision(),row.document())),
                409,"TOOL_CHANGED_OR_UNAVAILABLE");
        return row;
    }
    Object restricted(Call<?> call,QuickToolMapper.Owner owner,SkillExecutionService.DraftLimit limit,
                      String verb,Map<String,Object> payload){
        require(limit.code().equals(payload.get("code")),403,"DRAFT_SCOPE_REQUIRED");
        if("lookup".equals(verb)){
            require(payload.size()==1,403,"DRAFT_SCOPE_REQUIRED");
            return current(owner,limit);
        }
        require(("commit".equals(verb)||"receipt".equals(verb)) && limit.description()!=null
                && "edit".equals(payload.get("op")) && payload.keySet().equals(Set.of("op","code","revision","document"))
                && (payload.get("revision") instanceof Integer || payload.get("revision") instanceof Long)
                && ((Number)payload.get("revision")).longValue()==limit.revision()
                && payload.get("document") instanceof Map<?,?> doc && limit.description().equals(doc.get("description")),
                403,"DRAFT_SCOPE_REQUIRED");
        var digest=PositionSkillService.hash(SkillCanonicalJson.write(Map.of("snapshot",call.snapshot(),"input",payload)));
        var key=receiptKey(call,"private-draft-edit-v1");
        if("receipt".equals(verb)){
            var old=receipts.find(key);require(old!=null,404,"DOMAIN_RECEIPT_NOT_FOUND");
            return PrivateToolCallReceipts.replay(old,"quick-tools",digest);
        }
        return receipts.apply(key,"quick-tools",digest,()->{
            var row=current(owner,limit);
            var expected=JSON.readValue(row.document(),Map.class);
            require(expected.get("title") instanceof String && expected.get("description") instanceof String,
                    409,"TOOL_CHANGED_OR_UNAVAILABLE");
            var previous=expected.put("description",limit.description());
            require(SkillCanonicalJson.write(expected).equals(SkillCanonicalJson.write(payload.get("document"))),
                    403,"DRAFT_SCOPE_REQUIRED");
            long revision=row.revision();
            if(!limit.description().equals(previous)){
                if(!"idea".equals(expected.get("operation")))document(expected);
                // Only change this field pair, even when an untrusted document contains equivalent JSON numbers.
                var fresh=lifecycle.editBasics(owner,row.code(),row.revision(),(String)expected.get("title"),limit.description());
                revision=Math.incrementExact(revision);
                require(fresh!=null && fresh.revision()==revision && SkillCanonicalJson.write(expected).equals(
                        SkillCanonicalJson.write(JSON.readValue(fresh.document(),Map.class))),409,"TOOL_CHANGED_OR_UNAVAILABLE");
            }
            return Map.of("code",row.code(),"revision",revision,"operation","edit");
        });
    }
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static String code(Map<String,Object> p){var code=p.get("code");require(code instanceof String && ((String)code).matches("t_[A-Za-z0-9_-]{22}"),400,"INVALID_TOOL_CODE");return (String)code;}
    static String document(Object value){ return QuickToolContract.document(value); }
    private Map<String,Object> change(QuickToolMapper.Owner owner,Map<String,Object> p){
        var op=p.get("op");require(op instanceof String,400,"INVALID_TOOL_ACTION");long now=System.currentTimeMillis();String code;long rev;
        if("create".equals(op)){require(p.keySet().equals(Set.of("op","document")),400,"INVALID_TOOL_INPUT");byte[] bytes=new byte[16];RANDOM.nextBytes(bytes);code="t_"+Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);require(tools.create(owner,code,document(p.get("document")),now)==1,409,"TOOL_CONFLICT");rev=1;}
        else {code=code(p);require(p.get("revision") instanceof Number n && n.longValue()>0 && n.longValue()==n.doubleValue(),400,"INVALID_REVISION");rev=((Number)p.get("revision")).longValue();int updated;
            switch((String)op){
                case "edit" -> {require(p.keySet().equals(Set.of("op","code","revision","document")),400,"INVALID_TOOL_INPUT");updated=tools.edit(owner,code,rev,document(p.get("document")),now);}
                case "publish" -> {require(p.keySet().equals(Set.of("op","code","revision","listed")) && p.get("listed") instanceof Boolean,400,"INVALID_TOOL_INPUT");updated=lifecycle.publish(owner,code,rev,(Boolean)p.get("listed"));}
                case "withdraw" -> {require(p.keySet().equals(Set.of("op","code","revision")),400,"INVALID_TOOL_INPUT");updated=lifecycle.withdraw(owner,code,rev);}
                default -> throw new cn.jia.agent.position.PositionSkillException(400,"INVALID_TOOL_ACTION");
            }
            require(updated==1,409,"TOOL_CHANGED_OR_UNAVAILABLE");rev++;
        }
        return Map.of("code",code,"revision",rev,"operation",op);
    }
}
