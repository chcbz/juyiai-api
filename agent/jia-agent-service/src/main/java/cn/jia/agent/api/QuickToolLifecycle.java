package cn.jia.agent.api;

import cn.jia.agent.mapper.QuickToolMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import java.util.Map;
import static cn.jia.agent.position.PositionSkillException.require;

@Service
class QuickToolLifecycle {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private final QuickToolMapper tools;
    private final QuickToolPublicationCheck publication;
    private final boolean taskOrders;
    QuickToolLifecycle(QuickToolMapper tools,QuickToolPublicationCheck publication,@Value("${jia.agent.quick-tools.task-orders-enabled:false}") boolean taskOrders){this.tools=tools;this.publication=publication;this.taskOrders=taskOrders;}
    @Transactional public QuickToolMapper.AuthorDraft editBasics(QuickToolMapper.Owner owner,String code,long revision,String title,String description){
        require(!title.isBlank() && title.length()<=80 && !description.isBlank() && description.length()<=1200,400,"INVALID_TEXT");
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
        QuickToolContract.document(doc);
        if("task".equals(operation)){
            var snapshot=taskTerms(owner,doc,rev+1);
            return tools.publishTask(owner,code,rev,listed,JSON.writeValueAsString(snapshot),now);
        }else{
            require(operation!=null && QuickToolContract.LOCAL.contains(operation),409,"UNKNOWN_PUBLISHED_OPERATION");
            return tools.publish(owner,code,rev,listed,now);
        }
    }
    PublishedToolOrders.Publication taskTerms(QuickToolMapper.Owner owner, Map<?,?> doc, long revision){
        require("task".equals(doc.get("operation")),409,"TASK_TOOL_REQUIRED");
        require(taskOrders,409,"TASK_PUBLICATION_NOT_READY");
        var mime=QuickToolContract.outputMimeType(doc);var pin=publication.requireCandidate(owner,doc);
        return new PublishedToolOrders.Publication((String)doc.get("title"),(String)doc.get("delivery"),(String)doc.get("agentId"),mime,((Number)doc.get("priceWen")).longValue(),pin,revision,QuickToolContract.acceptanceMode(doc),(String)doc.get("resultSkill"),QuickToolContract.program(doc));
    }
    @Transactional public int withdraw(QuickToolMapper.Owner owner,String code,long rev){
        var row=tools.owned(owner,code);require(row!=null,404,"TOOL_NOT_FOUND");require(row.published() && row.revision()==rev,409,"TOOL_CHANGED_OR_UNAVAILABLE");
        return tools.withdraw(owner,code,rev,System.currentTimeMillis());
    }
}
