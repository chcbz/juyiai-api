package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.service.*;
import cn.jia.agent.position.PositionSkillService;
import cn.jia.core.entity.JsonRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import java.security.SecureRandom;
import static cn.jia.agent.position.PositionSkillException.require;

@RestController
@RequestMapping("/internal/agent/executions/{e}/runs/{r}/business/quick-tools")
public final class ExecutionQuickToolsController extends RunningExecutionEndpoint {
    private final QuickToolMapper tools;
    private final QuickToolWeChatCode wechat;
    private final ToolMakerInstallation makers;
    private final QuickToolPublicationCheck publication;
    @org.springframework.beans.factory.annotation.Value("${jia.agent.quick-tools.task-orders-enabled:false}") private boolean taskOrders;
    private final PrivateToolCallReceipts receipts;
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final SecureRandom RANDOM=new SecureRandom();
    ExecutionQuickToolsController(SkillExecutionService executions,QuickToolMapper tools,ToolMakerInstallation makers,PrivateToolCallReceipts receipts,QuickToolWeChatCode wechat,QuickToolPublicationCheck publication){super(executions);this.publication=publication;this.wechat=wechat;this.tools=tools;this.makers=makers;this.receipts=receipts;}
    public record Input(Map<String,Object> payload,String snapshotSha256,Fence fence) implements BoundInput {}
    @PostMapping("/{verb:lookup|commit|receipt}") public ResponseEntity<?> invoke(@PathVariable String e,@PathVariable String r,@PathVariable String verb,@RequestBody JsonRequest<Input> request,Authentication auth){
        var c=call(auth,e,r,request);var p=c.input().payload();require(p!=null,400,"INVALID_TOOL_INPUT");
        boolean qr=verb.equals("lookup") && p.keySet().equals(Set.of("code","format")) && "wxacode".equals(p.get("format"));
        Object result=executions.withRunningSkills(c.actor(),e,r,c.fence(),c.snapshot(),grant->{
            var a=grant.subject();require(grant.privateConversation() && a.ownerJiacn().equals(a.executorOwnerJiacn()),403,"PRIVATE_OWNER_REQUIRED");
            var rows=ExecutionSkillSelection.bound(c,grant.selections(),receipts);require(rows.size()==1 && !Boolean.FALSE.equals(rows.getFirst().get("domainApi")) && rows.getFirst().get("skill") instanceof Map,403,"TOOL_MAKER_REQUIRED");
            makers.verify(new SkillCapabilityLookup.Scope(a.tenantId(),a.clientId(),a.ownerJiacn(),a.agentId()),grant.installation(),grant.host(),(Map<?,?>)rows.getFirst().get("skill"));
            var owner=new QuickToolMapper.Owner(a.tenantId(),a.clientId(),a.ownerJiacn());
            if(verb.equals("lookup")){
                if(qr){var row=tools.owned(owner,code(p));require(row!=null && row.published(),404,"PUBLISHED_TOOL_REQUIRED");return row.code();}
                if(p.equals(Map.of("format","capabilities")))return QuickToolContract.describe(taskOrders);
                if(p.isEmpty())return tools.mine(owner);
                require(p.keySet().equals(Set.of("code")),400,"INVALID_TOOL_INPUT");var row=tools.owned(owner,code(p));require(row!=null,404,"TOOL_NOT_FOUND");return row;
            }
            var hash=PositionSkillService.hash(SkillCanonicalJson.write(Map.of("resource","quick-tools","input",p,"snapshot",c.snapshot())));var k=receiptKey(c,"domain-"+hash);
            if(verb.equals("receipt")){var old=receipts.find(k);require(old!=null,404,"DOMAIN_RECEIPT_NOT_FOUND");return PrivateToolCallReceipts.replay(old,"quick-tools",hash);}
            return receipts.apply(k,"quick-tools",hash,()->change(owner,p));
        });
        return ok(qr?wechat.image((String)result):result);
    }
    private static String code(Map<String,Object> p){var code=p.get("code");require(code instanceof String && ((String)code).matches("t_[A-Za-z0-9_-]{22}"),400,"INVALID_TOOL_CODE");return (String)code;}
    static String document(Object value){
        require(value instanceof Map,400,"INVALID_TOOL_DOCUMENT");var doc=(Map<?,?>)value;
        if("task".equals(doc.get("operation")))return QuickToolContract.taskDraft(doc);
        require(doc.get("operation") instanceof String && QuickToolContract.LOCAL.contains(doc.get("operation")),400,"INVALID_OPERATION");
        var calc=!"none".equals(doc.get("operation"));require(doc.keySet().equals(calc?Set.of("title","description","operation","leftLabel","rightLabel","digits"):Set.of("title","description","operation")),400,"INVALID_FIELDS");
        for(var key:calc?List.of("title","description","leftLabel","rightLabel"):List.of("title","description"))require(doc.get(key) instanceof String s && !s.isBlank() && s.length()<=(key.equals("description")?1200:80),400,"INVALID_TEXT");
        if(calc)require(doc.get("digits") instanceof Integer n && n>=0 && n<=6,400,"INVALID_PRECISION");return SkillCanonicalJson.write(doc);
    }
    private Map<String,Object> change(QuickToolMapper.Owner owner,Map<String,Object> p){
        var op=p.get("op");require(op instanceof String,400,"INVALID_TOOL_ACTION");long now=System.currentTimeMillis();String code;long rev;
        if("create".equals(op)){require(p.keySet().equals(Set.of("op","document")),400,"INVALID_TOOL_INPUT");byte[] bytes=new byte[16];RANDOM.nextBytes(bytes);code="t_"+Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);require(tools.create(owner,code,document(p.get("document")),now)==1,409,"TOOL_CONFLICT");rev=1;}
        else {code=code(p);require(p.get("revision") instanceof Number n && n.longValue()>0 && n.longValue()==n.doubleValue(),400,"INVALID_REVISION");rev=((Number)p.get("revision")).longValue();int updated;
            switch((String)op){
                case "edit" -> {require(p.keySet().equals(Set.of("op","code","revision","document")),400,"INVALID_TOOL_INPUT");updated=tools.edit(owner,code,rev,document(p.get("document")),now);}
                case "publish" -> {require(p.keySet().equals(Set.of("op","code","revision","listed")) && p.get("listed") instanceof Boolean,400,"INVALID_TOOL_INPUT");var row=tools.owned(owner,code);require(row!=null && row.revision()==rev,409,"TOOL_CHANGED_OR_UNAVAILABLE");
                    var doc=JSON.readValue(row.document(),Map.class);var operation=doc.get("operation");
                    if("task".equals(operation)){
                        require(taskOrders,409,"TASK_PUBLICATION_NOT_READY");var pin=publication.requireCandidate(owner,doc);
                        var snapshot=new PublishedToolOrders.Publication((String)doc.get("title"),(String)doc.get("delivery"),(String)doc.get("agentId"),"image".equals(doc.get("output"))?"image/png":"application/octet-stream",((Number)doc.get("priceWen")).longValue(),pin,rev+1);
                        updated=tools.publishTask(owner,code,rev,(Boolean)p.get("listed"),JSON.writeValueAsString(snapshot),now);
                    }else{
                        require(operation!=null && QuickToolContract.LOCAL.contains(operation),409,"UNKNOWN_PUBLISHED_OPERATION");
                        updated=tools.publish(owner,code,rev,(Boolean)p.get("listed"),now);
                    }}
                case "withdraw" -> {require(p.keySet().equals(Set.of("op","code","revision")),400,"INVALID_TOOL_INPUT");updated=tools.withdraw(owner,code,rev,now);}
                default -> throw new cn.jia.agent.position.PositionSkillException(400,"INVALID_TOOL_ACTION");
            }
            require(updated==1,409,"TOOL_CHANGED_OR_UNAVAILABLE");rev++;
        }
        return Map.of("code",code,"revision",rev,"operation",op);
    }
}
