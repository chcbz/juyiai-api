package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.position.PositionSkillService;
import cn.jia.agent.service.AgentTaskCreationOperationService;
import cn.jia.agent.service.NativeTaskPreparation;
import cn.jia.agent.service.SkillCanonicalJson;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import static cn.jia.agent.api.ToolSubmissionTiming.Phase;
import static cn.jia.agent.position.PositionSkillException.require;

/** Receipt and ordinary task/quote/assignment commit together. Reading a receipt never dispatches. */
@Service
public class PublishedToolOrders {
    private final cn.jia.agent.mapper.QuickToolMapper tools;
    private final QuickToolLifecycle lifecycle;
    private final JdbcTemplate db;
    static final int SLOTS=5, PAGE=16;
    private final ToolOrderCapacity capacity=new ToolOrderCapacity(SLOTS,PAGE);
    private final AgentTaskCreationOperationService creation;
    private final PublishedToolAssignment assignment;
    private final JsonMapper json=JsonMapper.builder().build();
    public PublishedToolOrders(JdbcTemplate db,AgentTaskCreationOperationService creation,PublishedToolAssignment assignment,cn.jia.agent.mapper.QuickToolMapper tools,QuickToolLifecycle lifecycle){
        this.tools=tools;this.lifecycle=lifecycle;
        this.db=db;this.creation=creation;this.assignment=assignment;
    }
    // The persisted program member is the original signed fixed-execution slot. Its mode
    // discriminates offline source and direct operation; old publication hashes stay stable.
    public record Publication(String title,String delivery,String agentId,String mime,long priceWen,NativeTaskPreparation.Instruction instruction,long revision,String acceptanceMode,@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String resultSkill,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Map<String,String> program) {
        public Publication {if(acceptanceMode==null)acceptanceMode="manual";}
    }
    public record ActionInput(String agent,Map<String,String> parameters,long deadline) {
        @Override public String toString(){return "ActionInput[redacted]";}
    }
    public record Receipt(String code,String taskId,String publicationSha,long priceWen,String acceptanceMode,String acceptanceStatus,String acceptedOutputId) {}
    static String digest(Object value){return PositionSkillService.hash(SkillCanonicalJson.write(value));}
    static String draftSha(String code,long revision,String document){return digest(List.of("tool-draft-v1",code,revision,document));}
    @Transactional(rollbackFor=Exception.class)
    public Receipt confirm(Actor actor,String code,String key,String expected,String text){
        return place(actor,code,key,expected,text,false,List.of());
    }
    @Transactional(rollbackFor=Exception.class)
    public Receipt tryDraft(Actor actor,String code,String key,String expected,String text){
        return place(actor,code,key,expected,text,true,List.of());
    }
    @Transactional(rollbackFor=Exception.class)
    public Receipt place(Actor actor,String code,String key,String expected,String text,boolean draft,List<AgentTaskCreationOperationService.InputReference> attachments){

        return place(actor,code,key,expected,text,draft,attachments,false);
    }
    @Transactional(rollbackFor=Exception.class)
    public Receipt place(Actor actor,String code,String key,String expected,String text,boolean draft,List<AgentTaskCreationOperationService.InputReference> attachments,boolean autoConsent){
        return place(actor,code,key,expected,text,draft,attachments,autoConsent,null);
    }
    @Transactional(rollbackFor=Exception.class)
    public Receipt place(Actor actor,String code,String key,String expected,String text,boolean draft,List<AgentTaskCreationOperationService.InputReference> attachments,boolean autoConsent,ActionInput action){
        return submitOrder(actor,code,key,expected,text,draft,attachments,autoConsent,action,new ToolSubmissionTiming());
    }
    @Transactional(rollbackFor=Exception.class)
    public Receipt submitOrder(Actor actor,String code,String key,String expected,String text,boolean draft,List<AgentTaskCreationOperationService.InputReference> attachments,boolean autoConsent,ActionInput action,ToolSubmissionTiming timing){
        timing.transaction();
        try{return createOrReplay(actor,code,key,expected,text,draft,attachments,autoConsent,action,timing);}
        catch(RuntimeException e){timing.failed();throw e;}
        finally{timing.next(Phase.FINISH);}
    }
    private Receipt createOrReplay(Actor actor,String code,String key,String expected,String text,boolean draft,List<AgentTaskCreationOperationService.InputReference> attachments,boolean autoConsent,ActionInput action,ToolSubmissionTiming timing){
        var operation=operation(actor,code,key,expected,text,draft);
        var request=requestHash(expected,text,attachments,autoConsent,action);
        db.update("INSERT INTO agent_quick_tool_order(operation_sha,request_sha,tenant_id,client_id,owner_jiacn,payer,code,publication_sha) VALUES(?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE operation_sha=operation_sha",operation,request,actor.tenantId(),actor.clientId(),actor.ownerJiacn(),actor.actorId(),code,expected);
        var row=db.queryForMap("SELECT request_sha,task_id,price_wen,acceptance_mode,acceptance_status,accepted_output_id FROM agent_quick_tool_order WHERE operation_sha=? FOR UPDATE",operation);
        var prior=receipt(row,request,code,expected);
        if(prior!=null){timing.replay();return prior;}
        timing.next(Phase.TERMS);
        Publication pub;
        if(draft){
            var owner=new cn.jia.agent.mapper.QuickToolMapper.Owner(actor.tenantId(),actor.clientId(),actor.ownerJiacn());
            var current=tools.lockOwnedDraft(owner,code);
            require(current!=null,404,"TOOL_NOT_FOUND");
            require(expected.equals(draftSha(code,current.revision(),current.document())),409,"TOOL_DRAFT_CHANGED");
            pub=lifecycle.taskTerms(owner,json.readValue(current.document(),Map.class),current.revision());
        }else{
            // Cleared when withdrawn; local-only documents do not carry a server-sealed publication.
            var snapshots=db.query("SELECT CAST(JSON_EXTRACT(published_json,'$.publication') AS CHAR) FROM agent_quick_tool WHERE code=? AND tenant_id=? AND client_id=? AND published_json IS NOT NULL FOR SHARE",(rs,n)->rs.getString(1),code,actor.tenantId(),actor.clientId());
            require(snapshots.size()==1 && snapshots.getFirst()!=null,409,"TOOL_PUBLICATION_UNAVAILABLE");
            var snapshot=snapshots.getFirst();require(expected.equals(digest(json.readValue(snapshot,Map.class))),409,"TOOL_PUBLICATION_CHANGED");
            pub=json.readValue(snapshot,Publication.class);
        }
        require((autoConsent?"auto":"manual").equals(pub.acceptanceMode()),409,"TOOL_ACCEPTANCE_TERMS_CHANGED");
        if(pub.program()!=null && "capability".equals(pub.program().get("mode"))){
            require(action==null && attachments.size()==("file".equals(pub.program().get("input"))?1:0) && text!=null && !text.isBlank(),400,"INVALID_DIRECT_TOOL_INPUT");
            lifecycle.requireDirect(pub.program(),pub.instruction().packageSha256(),pub.mime());
        }
        cn.jia.agent.service.ToolResultActions.validate(pub.resultSkill(),action==null?null:action.parameters());
        require(action==null || (!draft && autoConsent && pub.priceWen()==0),409,"TOOL_ACTION_UNAVAILABLE");
        String resultAction=action==null?null:json.writeValueAsString(cn.jia.agent.service.ToolResultActions.Action.forRuntime(
                pub.resultSkill(),action.agent(),pub.title(),action.parameters(),action.deadline()));
        var scope=new AgentTaskCreationOperationService.Scope(actor.tenantId(),actor.clientId(),actor.ownerJiacn());
        var cmd=new AgentTaskCreationOperationService.CreateCommand(2,pub.title(),true,pub.delivery()+"\n\n"+text,false,null,false,null,attachments);
        timing.next(Phase.CAPACITY);
        var reservation=capacity.admit(actor,pub.agentId(),db);
        timing.next(Phase.CREATE);
        var task=creation.create(scope,"tool-"+operation,cmd);require(!task.replay(),409,"MISSING_ORIGINAL_TOOL_RECEIPT");
        Map<String,String> program=null;
        if(pub.program()!=null){
            require(action==null,409,"TOOL_ACTION_UNAVAILABLE");
            program=new java.util.LinkedHashMap<>(pub.program());
            program.put("text",text);
        }
        String taskId=task.receipt().taskId();
        reservation.bind(taskId);
        timing.next(Phase.ASSIGN);
        assignment.assign(actor,taskId,cn.jia.agent.service.FixedOrderInitialAction.KEY_PREFIX+operation,new PublishedToolAssignment.Terms(expected,pub.agentId(),pub.instruction(),pub.mime(),pub.priceWen(),program,
                program!=null && attachments.size()>1 ? cmd.inputRefs() : null));
        timing.next(Phase.RECEIPT);
        require(db.update("UPDATE agent_quick_tool_order SET task_id=?,price_wen=?,acceptance_mode=?,acceptance_status=?,result_action=? WHERE operation_sha=? AND task_id IS NULL",taskId,pub.priceWen(),pub.acceptanceMode(),autoConsent?"pending":null,resultAction,operation)==1,409,"TOOL_ORDER_CHANGED");
        return new Receipt(code,taskId,expected,pub.priceWen(),pub.acceptanceMode(),autoConsent?"pending":null,null);
    }
    static String operation(Actor actor,String code,String key,String expected,String text,boolean draft){
        require(code!=null && code.matches("t_[A-Za-z0-9_-]{22}") && key!=null && key.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}") && expected!=null && expected.matches("[0-9a-f]{64}") && text!=null && !text.isBlank() && text.length()<=4000,400,"INVALID_TOOL_CONFIRMATION");
        return digest(List.of(draft?"tool-draft-order-v1":"tool-order-v1",actor.tenantId(),actor.clientId(),actor.ownerJiacn(),actor.actorId(),code,key));
    }
    private static String requestHash(String expected,String text,List<AgentTaskCreationOperationService.InputReference> attachments,boolean autoConsent,ActionInput action){
        var request=attachments.isEmpty()?digest(List.of(expected,text)):digest(List.of(expected,text,attachments.stream().map(a->List.of(a.fileId(),a.version())).toList()));
        if(action!=null)request=digest(List.of(request,action.agent(),action.parameters(),action.deadline()));
        if(autoConsent)request=digest(List.of(request,"auto"));
        return request;
    }
    private static Receipt receipt(Map<String,Object> row,String request,String code,String expected){
        require(request.equals(row.get("request_sha")),409,"TOOL_CONFIRMATION_CHANGED");
        if(row.get("task_id")!=null)return new Receipt(code,(String)row.get("task_id"),expected,((Number)row.get("price_wen")).longValue(),(String)row.getOrDefault("acceptance_mode","manual"),(String)row.get("acceptance_status"),(String)row.get("accepted_output_id"));
        return null;
    }
    // Saturated ingress: preserve committed idempotent responses without inserting or locking new orders.
    public Receipt replayOnly(Actor actor,String code,String key,String expected,String text,boolean draft,List<AgentTaskCreationOperationService.InputReference> attachments,boolean autoConsent){
        var op=operation(actor,code,key,expected,text,draft);
        var rows=db.queryForList("SELECT request_sha,task_id,price_wen,acceptance_mode,acceptance_status,accepted_output_id FROM agent_quick_tool_order WHERE operation_sha=?",op);
        var prior=rows.isEmpty()?null:receipt(rows.getFirst(),requestHash(expected,text,attachments,autoConsent,null),code,expected);
        require(prior!=null,429,"TOOL_QUEUE_BUSY");
        return prior;
    }
    @Transactional(readOnly=true)
    public ToolOrderHistory.Page history(Actor actor,String before){
        return ToolOrderHistory.page(db,actor,before);
    }
    @Transactional(readOnly=true)
    public ToolOrderHistory.Detail detail(Actor actor,String code,String taskId){
        return ToolOrderHistory.detail(db,actor,read(actor,code,taskId));
    }
    @Transactional(readOnly=true)
    public Receipt read(Actor actor,String code,String taskId){
        var rows=db.query("SELECT publication_sha,price_wen,acceptance_mode,acceptance_status,accepted_output_id FROM agent_quick_tool_order WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND payer=? AND code=? AND task_id=?",(rs,n)->new Receipt(code,taskId,rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5)),actor.tenantId(),actor.clientId(),actor.ownerJiacn(),actor.actorId(),code,taskId);
        require(rows.size()==1,404,"TOOL_ORDER_NOT_FOUND");return rows.getFirst();
    }
}
