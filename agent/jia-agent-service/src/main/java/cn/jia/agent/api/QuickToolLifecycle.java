package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import cn.jia.agent.service.SkillCanonicalJson;
import static cn.jia.agent.position.PositionSkillService.hash;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static cn.jia.agent.position.PositionSkillException.require;

@Service
class QuickToolLifecycle {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private final QuickToolMapper tools;
    private final QuickToolPublicationCheck publication;
    private final boolean taskOrders;
    QuickToolLifecycle(QuickToolMapper tools,QuickToolPublicationCheck publication,@Value("${jia.agent.quick-tools.task-orders-enabled:false}") boolean taskOrders){this.tools=tools;this.publication=publication;this.taskOrders=taskOrders;}
    private static final java.security.SecureRandom RANDOM=new java.security.SecureRandom();
    @Transactional public QuickToolMapper.Summary createIdea(QuickToolMapper.Owner owner,String key,String title,
            String description,Map<String,Object> template){
        require(key!=null && key.matches("[A-Za-z0-9_-]{16,128}"),400,"INVALID_IDEMPOTENCY_KEY");
        require(!title.isBlank() && title.length()<=80 && description.length()<=1200,400,"INVALID_TEXT");
        var idea=new HashMap<String,Object>();
        idea.put("operation","idea");idea.put("title",title);idea.put("description",description);
        if(template!=null){QuickToolContract.taskDraft(template,true);idea.put("template",template);}
        var document=SkillCanonicalJson.write(idea);
        var request=hash(SkillCanonicalJson.write(List.of(owner.tenant(),owner.client(),owner.owner(),key)));
        var digest=hash(document);
        byte[] bytes=new byte[16];RANDOM.nextBytes(bytes);
        var candidate="t_"+Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        tools.reserveIdea(request,digest,candidate);
        var receipt=tools.ideaRequest(request);
        require(receipt!=null && digest.equals(receipt.documentSha()),409,"TOOL_IDEA_CONFLICT");
        if(candidate.equals(receipt.code())){
            require(tools.create(owner,candidate,document,System.currentTimeMillis())==1,409,"TOOL_CONFLICT");
        }else{
            var row=tools.owned(owner,receipt.code());
            require(row!=null && row.revision()==1 && !row.published(),409,"TOOL_CHANGED_OR_UNAVAILABLE");
        }
        return new QuickToolMapper.Summary(receipt.code(),title,false,false,false,"idea",description);
    }
    @Transactional public QuickToolMapper.AuthorDraft editBasics(QuickToolMapper.Owner owner,String code,long revision,String title,String description){
        require(!title.isBlank() && title.length()<=80 && description.length()<=1200,400,"INVALID_TEXT");
        if(description.isBlank()){
            var row=tools.owned(owner,code);
            require(row!=null && row.revision()==revision,409,"TOOL_CHANGED_OR_UNAVAILABLE");
            require("idea".equals(JSON.readValue(row.document(),Map.class).get("operation")),400,"INVALID_TEXT");
        }
        require(tools.editBasics(owner,code,revision,title,description,System.currentTimeMillis())==1,409,"TOOL_CHANGED_OR_UNAVAILABLE");
        return tools.authorDraft(owner,code);
    }
    @Transactional public QuickToolMapper.AuthorDraft editDraft(QuickToolMapper.Owner owner,String code,long revision,Map<String,Object> draft){
        var document=QuickToolContract.document(draft);
        require(tools.edit(owner,code,revision,document,System.currentTimeMillis())==1,409,"TOOL_CHANGED_OR_UNAVAILABLE");
        return tools.authorDraft(owner,code);
    }
    @Transactional public int publish(QuickToolMapper.Owner owner,String code,long rev,boolean listed){
        long now=System.currentTimeMillis();var row=tools.owned(owner,code);require(row!=null,404,"TOOL_NOT_FOUND");require(row.revision()==rev,409,"TOOL_CHANGED_OR_UNAVAILABLE");
        var doc=JSON.readValue(row.document(),Map.class);var operation=doc.get("operation");
        require(!"idea".equals(operation),409,"TOOL_IDEA_INCOMPLETE");
        QuickToolContract.document(doc);
        if("task".equals(operation)){
            var snapshot=taskTerms(owner,doc,rev+1);
            return tools.publishTask(owner,code,rev,listed,JSON.writeValueAsString(snapshot),now);
        }else{
            require(operation!=null && QuickToolContract.LOCAL.contains(operation),409,"UNKNOWN_PUBLISHED_OPERATION");
            return tools.publish(owner,code,rev,listed,now);
        }
    }
    // Operator grants are independent of tool documents. An empty list disables publication and new orders.
    private Map<String,DirectGrant> direct=Map.of();
    private record DirectGrant(String sha,String mime,boolean file){}
    @org.springframework.beans.factory.annotation.Autowired
    void setDirectGrants(@Value("${jia.agent.quick-tools.direct-grants:}") String config){
        var grants=new HashMap<String,DirectGrant>();
        if(!config.isBlank())for(var item:config.split(",",-1)){
            var parts=item.strip().split(":",-1);
            boolean file=parts.length==4 && "file".equals(parts[3]);
            if((parts.length!=3 && !file) || !parts[0].matches("[a-z][a-z0-9_.-]{0,99}") || !parts[1].matches("[a-f0-9]{64}")
                || !parts[2].matches("[a-z0-9.+-]+/[a-z0-9.+-]+") || grants.putIfAbsent(parts[0],new DirectGrant(parts[1],parts[2],file))!=null)
                throw new IllegalArgumentException("Invalid direct capability grant");
        }
        direct=Map.copyOf(grants);
    }
    Map<String,String> directOperations(){
        return direct.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,e->e.getValue().mime()));
    }
    List<String> directFileOperations(){
        return direct.keySet().stream().filter(key->direct.get(key).file()).sorted().toList();
    }
    void requireDirect(Map<String,String> spec,String sha,String mime){
        require(new DirectGrant(sha,mime,"file".equals(spec.get("input"))).equals(direct.get(spec.get("operation"))),409,"TOOL_CAPABILITY_UNAVAILABLE");
    }
    PublishedToolOrders.Publication taskTerms(QuickToolMapper.Owner owner, Map<?,?> doc, long revision){
        require("task".equals(doc.get("operation")),409,"TASK_TOOL_REQUIRED");
        require(taskOrders,409,"TASK_PUBLICATION_NOT_READY");
        var mime=QuickToolContract.outputMimeType(doc);var pin=publication.requireCandidate(owner,doc);
        var spec=QuickToolContract.fixedExecution(doc);
        if(spec!=null && "capability".equals(spec.get("mode")))requireDirect(spec,pin.packageSha256(),mime);
        return new PublishedToolOrders.Publication((String)doc.get("title"),(String)doc.get("delivery"),(String)doc.get("agentId"),mime,((Number)doc.get("priceWen")).longValue(),pin,revision,QuickToolContract.acceptanceMode(doc),(String)doc.get("resultSkill"),spec);
    }
    @Transactional public int withdraw(QuickToolMapper.Owner owner,String code,long rev){
        var row=tools.owned(owner,code);require(row!=null,404,"TOOL_NOT_FOUND");require(row.published() && row.revision()==rev,409,"TOOL_CHANGED_OR_UNAVAILABLE");
        return tools.withdraw(owner,code,rev,System.currentTimeMillis());
    }
}
