package cn.jia.agent.service;

import cn.jia.agent.messaging.MessageSendSkill;
import cn.jia.agent.messaging.VideoResultSkill;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.PersonalWorkspaceExecutionService.OwnerScope;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import cn.jia.agent.security.AgentRuntimeAuthenticationService.Proof;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.Set;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Order-owned action, executed on the original committed artifact before submission.
 * Only the owner-side skill sees private arguments, never the public worker. */
@Service
@lombok.extern.slf4j.Slf4j
public class ToolResultActions implements TaskResultActionService {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final int MAX_BYTES=65536;
    private final PersonalWorkspaceExecutionService executions;
    private final MessageSendSkill messages;

    private final JdbcTemplate db;
    private final VideoResultSkill videos;
    public ToolResultActions(PersonalWorkspaceExecutionService executions,MessageSendSkill messages,VideoResultSkill videos,JdbcTemplate db) {
        this(executions,messages,videos,db,event->{});
    }
    private final org.springframework.context.ApplicationEventPublisher events;
    @org.springframework.beans.factory.annotation.Autowired
    public ToolResultActions(PersonalWorkspaceExecutionService executions,MessageSendSkill messages,VideoResultSkill videos,
                             JdbcTemplate db,org.springframework.context.ApplicationEventPublisher events) {
        this.events=events;
        this.executions=executions;this.messages=messages;this.videos=videos;this.db=db;
    }
    // Only new, explicitly opted-in orders. Old device tickets must never be replayed as new actions.
    public record Action(String skill,String agent,String title,Map<String,String> parameters,long deadline,
                         String protocol,Artifact artifact,Receipt receipt) {
        public static Action forRuntime(String skill,String agent,String title,Map<String,String> parameters,long deadline) {
            return new Action(skill,agent,title,parameters,deadline,"runtime-v1",null,null);
        }
        @Override public String toString(){return "Action[redacted]";}
    }
    public record Receipt(String phase,String binding,String claimSha,long until,String materialSha,String bvid) {}
    private record Order(String operation,String publication,Action action) {}
    public static Map<String,String> decode(String json) {
        return json==null?null:JSON.readValue(json,new tools.jackson.core.type.TypeReference<Map<String,String>>(){});
    }
    public static void validate(String skill,Map<String,String> parameters) {
        if(skill==null){
            require(parameters==null,400,"UNEXPECTED_TOOL_PARAMETERS");
            return;
        }
        boolean video=VideoResultSkill.KEY.equals(skill);
        require(video || MessageSendSkill.KEY.equals(skill),400,"INVALID_RESULT_SKILL");
        require(parameters!=null && parameters.keySet().equals(video?Set.of("channel","account","mid","publish"):Set.of("channel","account"))
                && (!video || ("PUBLIC".equals(parameters.get("publish")) && VideoResultSkill.mid(parameters.get("mid"))))
                && parameters.get("channel")!=null && MessageSendSkill.valid(parameters.get("channel"),parameters.get("account")),400,"INVALID_ACCOUNT");
    }
    @Override public boolean execute(OwnerScope owner,String order,String snapshot,Artifact artifact) {
        var action=JSON.readValue(snapshot,Action.class);
        if(!"runtime-v1".equals(action.protocol()) || artifact==null)return false;
        try {
            validate(action.skill(),action.parameters());
            if(action.artifact()!=null && !artifact.equals(action.artifact()))return false;
            Receipt receipt=action.receipt();
            if(receipt!=null) {
                if(action.artifact()==null)return false;
                if("ACCEPTED".equals(receipt.phase()))return true;
                if(!Set.of("RENDER","PREPARING","CHECK","PUBLIC","SENDING").contains(receipt.phase()))return false;
                if("SENDING".equals(receipt.phase()) && receipt.until()<=System.currentTimeMillis())return false;
            }
            if(action.deadline()<=System.currentTimeMillis())return false;
            if(action.artifact()==null) {
                // Record only the identity of the one original committed output. No outbox or content copy.
                if(read(owner,artifact)==null)return false;
                int changed=db.update("""
                    UPDATE agent_quick_tool_order SET result_action=JSON_SET(result_action,'$.artifact',CAST(? AS JSON))
                    WHERE operation_sha=? AND tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?
                      AND acceptance_status='pending' AND acceptance_mode='auto' AND price_wen=0
                      AND result_action=CAST(? AS JSON)
                    """,JSON.writeValueAsString(artifact),order,owner.tenantId(),owner.clientId(),owner.ownerJiacn(),artifact.task(),snapshot);
                if(changed==1) {
                    var target=new Scope(owner.tenantId(),owner.clientId(),owner.ownerJiacn(),action.agent());
                    if(MessageSendSkill.KEY.equals(action.skill()))wake(target);
                    else if(VideoResultSkill.KEY.equals(action.skill()))wakeResult(target);
                }
            }
            // Reuse the durable order review for missed notifications and due read-only checks.
            else if(VideoResultSkill.KEY.equals(action.skill()) && (receipt==null ||
                    (Set.of("PREPARING","CHECK").contains(receipt.phase()) && receipt.until()<=System.currentTimeMillis()))) {
                wakeResult(new Scope(owner.tenantId(),owner.clientId(),owner.ownerJiacn(),action.agent()));
            }
            throw new Pending();
        } catch(PositionSkillException denied) {
            if(denied.status()>=500)throw denied;
            return false;
        } catch(IOException failure) {throw new java.io.UncheckedIOException(failure);}
    }

    // Only committed, newly claimable work. An autocommit CAS is already visible here.
    private void wakeResult(Scope scope) {
        afterCommit(()->{
            try {events.publishEvent(new cn.jia.agent.entity.ResultWorkAvailable(
                    scope.tenantId(),scope.clientId(),scope.ownerJiacn(),scope.agentId()));}
            catch(RuntimeException failure){log.warn("Result wake failed; order review will retry");}
        });
    }
    private void wake(Scope scope) {
        Runnable hint=()->{
            try {events.publishEvent(new cn.jia.agent.entity.MessageWorkAvailable(
                    scope.tenantId(),scope.clientId(),scope.ownerJiacn(),scope.agentId()));}
            catch(RuntimeException failure){log.warn("Message wake failed; runtime recovery retained",failure);}
        };
        afterCommit(hint);
    }
    private static void afterCommit(Runnable hint) {
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit(){hint.run();}
                    });
        } else hint.run();
    }
    private static Scope scope(Proof proof) {
        var a=proof.scope();return new Scope(a.tenantId(),a.clientId(),a.ownerJiacn(),a.agentId());
    }
    private static String claim(Proof p,String operation,String nonce) {
        return hash(SkillCanonicalJson.write(List.of(operation,p.installationId(),p.hostId(),p.scope().runtimeInstanceId(),p.sessionGeneration(),nonce)));
    }
    private static final String OWNED="""
        FROM agent_quick_tool_order q
        WHERE acceptance_status='pending' AND acceptance_mode='auto' AND price_wen=0
          AND tenant_id=? AND client_id=? AND owner_jiacn=? AND result_action->>'$.agent'=?
          AND result_action->>'$.protocol'='runtime-v1' AND result_action->>'$.artifact.task'=task_id
          AND CAST(result_action->>'$.deadline' AS UNSIGNED)>?
          AND EXISTS (SELECT /*+ QB_NAME(bound) */ 1
        """+cn.jia.agent.mapper.AgentExternalServicePolicyMapper.BOUND_IDENTITIES+"""
            WHERE BINARY i.tenant_id=BINARY q.tenant_id AND BINARY i.client_id=BINARY q.client_id
              AND BINARY i.owner_jiacn=BINARY q.owner_jiacn AND BINARY i.canonical_agent_id=BINARY (q.result_action->>'$.agent')
              AND i.lifecycle_status='ACTIVE' AND i.canonical_type!='SYSTEM')
        """;
    private static final String MESSAGE="""
         AND ((result_action->>'$.skill'='message-send' AND result_action->>'$.receipt.phase' IS NULL)
           OR (result_action->>'$.skill'='bilibili-publish' AND result_action->>'$.receipt.phase'='PUBLIC'))
        """;
    private static final String VIDEO_SCOPE="""
         AND result_action->>'$.skill'='bilibili-publish' AND publication_sha=? AND result_action->>'$.parameters.mid'=?
        """;
    private static final String VIDEO=VIDEO_SCOPE+"""
         AND (result_action->>'$.receipt.phase' IS NULL OR
              (result_action->>'$.receipt.phase'='CHECK' AND CAST(result_action->>'$.receipt.until' AS UNSIGNED)<=?))
        """;
    // Only job-aware callers can rotate the preparation claim. Legacy RENDER is never replayed.
    private static final String JOBS=VIDEO_SCOPE+"""
         AND (result_action->>'$.receipt.phase' IS NULL OR
              (result_action->>'$.receipt.phase' IN ('PREPARING','CHECK') AND CAST(result_action->>'$.receipt.until' AS UNSIGNED)<=?))
        """;
    // Discovery is only a hint. Authorize before the order lock, then recheck scope,
    // deadline and phase under that lock (including when another consumer won the race).
    private record Candidate(String operation,String filter,VideoResultSkill.Selection selection) {}
    private List<Object> parameters(Proof proof,VideoResultSkill.Selection selection) {
        var s=scope(proof);
        long now=System.currentTimeMillis();
        var args=new java.util.ArrayList<Object>(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),s.agentId(),now));
        if(selection!=null)args.addAll(List.of(selection.publicationSha(),selection.mid(),now));
        return args;
    }
    private Candidate discover(Proof proof,VideoResultSkill.Selection selection,boolean jobs) {
        String filter=OWNED+(selection==null?MESSAGE:jobs?JOBS:VIDEO);
        // On an empty queue MySQL can otherwise scan all pending orders once per binding.
        // Only constrain discovery; the ownership predicate and locked recheck remain identical.
        String discovery=filter+" ORDER BY ";
        var candidates=db.queryForList("SELECT /*+ NO_SEMIJOIN(@bound) */ operation_sha "+discovery+"next_review_at,operation_sha LIMIT 1",
                String.class,parameters(proof,selection).toArray());
        return candidates.isEmpty()?null:new Candidate(candidates.getFirst(),filter,selection);
    }
    private Order select(Proof proof,String operation) {
        return lockOrder(proof,new Candidate(operation,OWNED,null));
    }
    private Order lockOrder(Proof proof,Candidate candidate) {
        var args=parameters(proof,candidate.selection());
        args.add(candidate.operation());
        var rows=db.query("SELECT operation_sha,publication_sha,result_action "+candidate.filter()+" AND operation_sha=? FOR UPDATE",
                (r,i)->new Order(r.getString(1),r.getString(2),JSON.readValue(r.getString(3),Action.class)),args.toArray());
        if(rows.isEmpty())return null;
        var order=rows.getFirst();
        validate(order.action.skill,order.action.parameters);
        return order;
    }
    private void save(Order order,Receipt receipt) {
        require(db.update("""
                UPDATE agent_quick_tool_order SET result_action=JSON_SET(result_action,'$.receipt',CAST(? AS JSON))
                WHERE operation_sha=? AND acceptance_status='pending'
                """,JSON.writeValueAsString(receipt),order.operation)==1,409,"RESULT_CHANGED");
    }
    private String content(Proof p,Action action) {
        var s=scope(p);
        try {
            String text=read(new OwnerScope(s.tenantId(),s.clientId(),s.ownerJiacn()),action.artifact);
            require(text!=null,409,"RESULT_CHANGED");return text;
        } catch(IOException failure){throw new java.io.UncheckedIOException(failure);}
    }
    /** A negative hint can skip an empty claim. Never authorize or deliver from this read. */
    public boolean hasPendingMessage(Proof proof) {
        return discover(proof,null,false)!=null;
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public List<MessageSendSkill.Delivery> takeMessage(Proof p,String id,String sha) {
        var s=scope(p);
        var candidate=discover(p,null,false);
        if(candidate==null)return List.of();
        String binding=messages.resultBinding(s,new MessageSendSkill.Selection(p.installationId(),p.hostId(),id,sha));
        var order=lockOrder(p,candidate);
        if(order==null)return List.of();
        var a=order.action;var args=a.parameters;var prior=a.receipt;
        String text;
        if(VideoResultSkill.KEY.equals(a.skill)) {
            require(prior!=null && prior.binding.equals(videos.resultBinding(s,args.get("mid"),order.publication))
                    && prior.bvid!=null && prior.bvid.matches("BV[0-9A-Za-z]{10}"),409,"VIDEO_PIN_CHANGED");
            text="https://www.bilibili.com/video/"+prior.bvid+"/";
        } else text=content(p,a);
        String nonce="r:"+UUID.randomUUID().toString().replace("-","");long until=Math.min(a.deadline,System.currentTimeMillis()+180000);
        save(order,new Receipt("SENDING",binding,claim(p,order.operation,nonce),until,
                prior==null?null:prior.materialSha,prior==null?null:prior.bvid));
        return List.of(new MessageSendSkill.Delivery(order.operation,args.get("channel"),args.get("account"),a.title,text,until,nonce));
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public MessageSendSkill.Result finishMessage(Proof p,String operation,String nonce,String status) {
        require(operation!=null && nonce!=null && status!=null && Set.of("ACCEPTED","REJECTED","UNKNOWN","EXPIRED","UNCONFIGURED").contains(status),400,"INVALID_MESSAGE_RESULT");
        String binding=messages.resultBinding(scope(p),null);
        var order=select(p,operation);var r=order==null?null:order.action.receipt;
        require(r!=null && "SENDING".equals(r.phase) && r.until>System.currentTimeMillis() && binding.equals(r.binding)
                && claim(p,operation,nonce).equals(r.claimSha),409,"MESSAGE_CONFLICT");
        save(order,new Receipt(status,binding,null,System.currentTimeMillis(),r.materialSha,r.bvid));
        return new MessageSendSkill.Result(operation,status);
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public boolean registerDevice(Proof p,VideoResultSkill.Registration request) {
        return videos.register(p,request);
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public List<VideoResultSkill.Job> takeVideo(Proof p,VideoResultSkill.Selection selection) {
        return claimVideo(p,selection,false);
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public List<VideoResultSkill.Job> takeJob(Proof p,VideoResultSkill.Selection selection) {
        return claimVideo(p,selection,true);
    }
    private List<VideoResultSkill.Job> claimVideo(Proof p,VideoResultSkill.Selection selection,boolean jobs) {
        videos.validateSelection(selection);
        var candidate=discover(p,selection,jobs);
        if(candidate==null)return List.of();
        String binding=videos.binding(p,selection);
        var order=lockOrder(p,candidate);
        if(order==null)return List.of();
        messages.resultBinding(scope(p),null);
        var a=order.action;var prior=a.receipt;
        require(prior==null || binding.equals(prior.binding),409,"VIDEO_PIN_CHANGED");
        boolean first=prior==null;String nonce=UUID.randomUUID().toString();
        String material=first?null:prior.materialSha;
        String source=first?content(p,a):null;
        String phase=first?(jobs?"PREPARING":"RENDER"):prior.phase;
        long due=System.currentTimeMillis()+("PREPARING".equals(phase)?15000:60000);
        save(order,new Receipt(phase,binding,claim(p,order.operation,nonce),due,material,null));
        return List.of(new VideoResultSkill.Job(order.operation,first?"QUEUED":phase,a.artifact.sha(),source,a.deadline,material,nonce));
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public String updateVideo(Proof p,String verb,VideoResultSkill.Update u) {
        require(u!=null && u.operation()!=null && u.claim()!=null && u.claim().length()==36,400,"INVALID_VIDEO_UPDATE");
        String binding=videos.binding(p,u.selection());
        var order=select(p,u.operation());var r=order==null?null:order.action.receipt;
        boolean seal="seal".equals(verb), publish="public".equals(verb), reject="reject".equals(verb);
        require((seal || publish || reject) && (reject || u.materialSha()!=null && u.materialSha().matches("[0-9a-f]{64}"))
                && (publish ? u.bvid()!=null && u.bvid().matches("BV[0-9A-Za-z]{10}"):u.bvid()==null),400,"INVALID_VIDEO_RECEIPT");
        require(r!=null && binding.equals(r.binding) && claim(p,u.operation(),u.claim()).equals(r.claimSha)
                && (seal || u.materialSha()==null ? Set.of("RENDER","PREPARING").contains(r.phase) : "CHECK".equals(r.phase))
                && java.util.Objects.equals(r.materialSha,seal?null:u.materialSha()),409,"VIDEO_CLAIM_CHANGED");
        String phase=seal?"CHECK":publish?"PUBLIC":"REJECTED";
        // Preserve the cross-order unique BV index, including publications from the previous protocol.
        // Only a final public fact, never a pickup row or manuscript.
        if(publish)db.update("""
            INSERT INTO agent_video_result(operation_sha,binding_sha,source_sha,deadline,phase,next_at,material_sha,bvid)
            VALUES(?,?,?,?,'PUBLIC',0,?,?)
            """,order.operation,binding,order.action.artifact.sha(),order.action.deadline,u.materialSha(),u.bvid());
        save(order,new Receipt(phase,binding,null,System.currentTimeMillis()+30000,u.materialSha(),u.bvid()));
        if(publish)wake(scope(p));
        return phase;
    }
    String read(OwnerScope owner,Artifact a) throws IOException {
        if(a.execution()==null || a.output()==null || a.sha()==null || a.target()==null || a.conversation()==null)return null;
        var e=executions.get(owner,a.execution());
        if(e==null || !a.execution().equals(e.executionId()) || !a.task().equals(e.taskId()) || e.runId()==null
                || !a.target().equals(e.targetAgentId()) || !a.conversation().equals(e.conversationId())
                || !"CONVERSATION".equals(e.executionMode())
                || !("OUTPUT_COMMITTED".equals(e.state()) || "RESULT_COMMITTED".equals(e.state())))return null;
        try(var output=executions.openConversationOutput(owner,a.execution(),e.runId(),a.output())) {
            if(!a.execution().equals(output.executionId()) || !a.output().equals(output.outputId())
                    || !a.sha().equals(output.sha256()) || !("text/plain".equals(output.contentMimeType()) || "text/markdown".equals(output.contentMimeType()))
                    || output.byteLength()<=0 || output.byteLength()>MAX_BYTES)return null;
            byte[] bytes=output.content().readNBytes(MAX_BYTES+1);
            if(bytes.length!=output.byteLength())return null;
            String text=UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return !text.isBlank() && a.sha().equals(hash(text))?text:null;
        }
    }
}
