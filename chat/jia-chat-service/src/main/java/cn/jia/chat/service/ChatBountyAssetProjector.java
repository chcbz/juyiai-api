package cn.jia.chat.service;

import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import cn.jia.chat.dao.ChatConversationDao;
import cn.jia.chat.dao.ChatMessageDao;
import cn.jia.chat.deliberation.ChatConversationEventEntity;
import cn.jia.chat.deliberation.ChatDeliberationDao;
import cn.jia.chat.deliberation.ChatInteractionStepStore;
import cn.jia.chat.entity.ChatConversationEntity;
import cn.jia.chat.entity.ChatMessageEntity;
import cn.jia.core.util.JsonUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Reconcile committed, owner-fenced output bytes into durable message/part/event facts.
 * A read or replay never creates assets, and this consumer never invokes a Provider.
 */
@Service
@ConditionalOnProperty(prefix = "chat.bounty-asset", name = "enabled", havingValue = "true")
public class ChatBountyAssetProjector {
    private static final Set<String> IMAGES = Set.of("image/png", "image/jpeg", "image/webp", "image/gif");
    private static final Set<String> AUDIO = Set.of("audio/mpeg", "audio/ogg", "audio/wav", "audio/mp4", "audio/webm");
    private final cn.jia.core.security.FixedTenantAdmissionPolicy partition;
    private final JdbcTemplate jdbc;
    private final ChatDeliberationService requests;
    private final ChatDeliberationDao events;
    private final ChatConversationDao conversations;
    private final ChatMessageDao messages;
    private final PersonalWorkspaceExecutionService executions;
    private final ChatConversationEventBroker broker;

    public ChatBountyAssetProjector(JdbcTemplate jdbc, ChatDeliberationService requests,
            ChatDeliberationDao events, ChatConversationDao conversations, ChatMessageDao messages,
            PersonalWorkspaceExecutionService executions, ChatConversationEventBroker broker,
            cn.jia.core.security.FixedTenantAdmissionPolicy partition) {
        this.partition = Objects.requireNonNull(partition);
        this.jdbc = Objects.requireNonNull(jdbc);
        this.requests = Objects.requireNonNull(requests);
        this.events = Objects.requireNonNull(events);
        this.conversations = Objects.requireNonNull(conversations);
        this.messages = Objects.requireNonNull(messages);
        this.executions = Objects.requireNonNull(executions);
        this.broker = Objects.requireNonNull(broker);
    }

    private cn.jia.agent.service.SkillExecutionService skills;
    private cn.jia.agent.service.AgentTaskMutationTransaction taskMutations;
    @org.springframework.beans.factory.annotation.Autowired
    public void setSkillProjectionServices(cn.jia.agent.service.SkillExecutionService skills,cn.jia.agent.service.AgentTaskMutationTransaction tasks) {
        this.skills=Objects.requireNonNull(skills);this.taskMutations=Objects.requireNonNull(tasks);
    }

    private ChatPrivateInbox inbox;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void setPrivateInbox(ChatPrivateInbox inbox){this.inbox=inbox;}
    private org.springframework.context.ApplicationEventPublisher activity;
    @org.springframework.beans.factory.annotation.Autowired
    void setActivityPublisher(org.springframework.context.ApplicationEventPublisher activity){this.activity=activity;}
    public record Candidate(String tenantId, String ownerJiacn, String clientId, String requestId,
            String stepId, String executionId) { }
    public record Asset(String assetId, String tenantId, String ownerJiacn, String clientId,
            String conversationId, long generation, String requestId, String stepId,
            String executionId, String runId, String outputId, String messageId,
            String partId, String kind, String mime, String sha256, long byteLength, long revision) { }

    /** Read-only scan; no task/Chat locks are held before the grant's task-root lock. */
    public List<Candidate> pending(String afterStepId, int limit) {
        if (limit < 1 || limit > 128) throw new IllegalArgumentException("Invalid scan limit");
        return pendingQuery(" AND (? IS NULL OR s.step_id > ?) ORDER BY s.step_id LIMIT ?", afterStepId, afterStepId, limit);
    }

    public List<Candidate> pendingExecution(cn.jia.agent.entity.WorkspaceExecutionProjectionHint hint) {
        return pendingQuery(" AND e.tenant_id=? AND BINARY e.tenant_id=BINARY ?"
                + " AND e.client_id=? AND BINARY e.client_id=BINARY ?"
                + " AND BINARY e.owner_jiacn=BINARY ? AND e.execution_id=? AND BINARY e.execution_id=BINARY ?",
                hint.tenantId(), hint.tenantId(), hint.clientId(), hint.clientId(), hint.ownerJiacn(),
                hint.executionId(), hint.executionId());
    }

    private List<Candidate> pendingQuery(String suffix, Object... parameters) {
        var args = new java.util.ArrayList<Object>();
        args.add(partition.businessTenantId());
        args.add(partition.businessTenantId());
        String clientFilter = "";
        if (partition.clientId() != null) {
            clientFilter = " AND s.client_id=? AND BINARY s.client_id=BINARY ?";
            args.add(partition.clientId()); args.add(partition.clientId());
        }
        java.util.Collections.addAll(args, parameters);
        // Plain equalities expose the step and scoped execution indexes. Keep
        // byte-exact checks as well: collations can fold case or trailing spaces.
        return jdbc.query("""
                SELECT s.tenant_id,s.owner_jiacn,s.client_id,s.request_id,s.step_id,l.execution_id
                FROM chat_interaction_step s
                JOIN chat_step_execution_link l ON l.step_id=s.step_id AND BINARY l.step_id=BINARY s.step_id
                  AND BINARY l.tenant_id=BINARY s.tenant_id AND BINARY l.owner_jiacn=BINARY s.owner_jiacn AND BINARY l.client_id=BINARY s.client_id
                JOIN agent_personal_workspace_execution e ON e.tenant_id=s.tenant_id AND e.client_id=s.client_id
                  AND e.owner_jiacn=s.owner_jiacn AND e.execution_id=l.execution_id
                  AND BINARY e.execution_id=BINARY l.execution_id
                  AND BINARY e.tenant_id=BINARY s.tenant_id AND BINARY e.client_id=BINARY s.client_id AND BINARY e.owner_jiacn=BINARY s.owner_jiacn
                  AND e.execution_state IN ('RESULT_COMMITTED','FAILED','INPUTS_REVOKED','CANCELLED') AND e.execution_mode='CONVERSATION'
                WHERE s.tenant_id=? AND BINARY s.tenant_id=BINARY ? AND e.execution_protocol_version=6 AND s.kind='EXECUTE' AND l.state='RUNNING'
                  AND (s.state='RUNNING' OR (s.state=e.execution_state AND e.execution_state='RESULT_COMMITTED'))
                """ + clientFilter + suffix, (rs, n) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6)), args.toArray());
    }

    /** All projection writes share TASK -> conversation -> execution locks; PRIVATE
     * begins at the conversation. Discovery is read-only and cannot select an old protocol. */
    @Transactional(rollbackFor = Exception.class)
    public int project(Candidate candidate) {
        if(candidate==null)throw new IllegalArgumentException("Missing candidate");
        if(!partition.businessTenantId().equals(candidate.tenantId())
                ||partition.clientId()!=null&&!partition.clientId().equals(candidate.clientId()))return 0;
        var roots=projectionRoot(candidate,false);
        if(roots.size()!=1)return 0;
        var locator=roots.getFirst();String task=(String)locator.get("task_id");
        String business=(String)locator.get("business_scope");
        java.util.function.Supplier<Integer> inConversation=()->{
            var live=conversations.lockScopedById(candidate.tenantId(),candidate.ownerJiacn(),candidate.clientId(),
                    (String)locator.get("conversation_id"));
            if(live==null||live.getDeletedAt()!=null||live.getLifecycleGeneration()==null
                    ||!candidate.tenantId().equals(live.getTenantId())||!candidate.ownerJiacn().equals(live.getJiacn())
                    ||!candidate.clientId().equals(live.getClientId()))return 0;
            var locked=projectionRoot(candidate,true);
            if(locked.size()!=1||!locator.equals(locked.getFirst()))throw new IllegalStateException("Projection root changed");
            return projectWithinRoot(candidate,live);
        };
        if("PRIVATE".equals(business)&&task==null&&locator.get("task_grant_id")==null
                &&locator.get("task_grant_version")==null&&locator.get("assignment_revision")==null)return inConversation.get();
        if(!"TASK".equals(business)||task==null)return 0;
        if(taskMutations==null)throw new IllegalStateException("Task projection lock unavailable");
        int projected=taskMutations.executeWithLockedTaskRootInOwnerScope(candidate.tenantId(),candidate.clientId(),candidate.ownerJiacn(),
                task,root->inConversation.get());
        if(projected>0 && activity!=null){
            activity.publishEvent(new TaskActivityChanged(candidate.tenantId(),candidate.clientId(),candidate.ownerJiacn(),task));
            activity.publishEvent(new TaskProjectionCommitted(candidate.tenantId(),candidate.clientId(),candidate.ownerJiacn(),task));
        }
        return projected;
    }
    record TaskProjectionCommitted(String tenant,String client,String owner,String task) {}
    private List<Map<String,Object>> projectionRoot(Candidate candidate,boolean lock) {
        return jdbc.queryForList("""
                SELECT task_id,business_scope,conversation_id,target_agent_id,task_grant_id,task_grant_version,assignment_revision
                FROM agent_personal_workspace_execution WHERE execution_protocol_version=6 AND execution_mode='CONVERSATION'
                  AND BINARY tenant_id=BINARY ? AND BINARY client_id=BINARY ? AND BINARY owner_jiacn=BINARY ?
                  AND BINARY execution_id=BINARY ?
                """+(lock?" FOR UPDATE":""),candidate.tenantId(),candidate.clientId(),candidate.ownerJiacn(),candidate.executionId());
    }
    private int projectWithinRoot(Candidate candidate,ChatConversationEntity live) {
        var request = requests.getRequest(candidate.tenantId(), candidate.ownerJiacn(),
                candidate.clientId(), candidate.requestId());
        if (request == null || request.steps() == null) return 0;
        var step = request.steps().stream().filter(value -> candidate.stepId().equals(value.stepId()))
                .findFirst().orElse(null);
        boolean repairLink = "RESULT_COMMITTED".equals(request.state()) && step != null
                && request.state().equals(step.state()) && "RUNNING".equals(step.executionState());
        if (!candidate.requestId().equals(request.requestId())
                || !("RUNNING".equals(request.state()) || repairLink)
                || step == null || !"EXECUTE".equals(step.kind()) || !("RUNNING".equals(step.state()) || repairLink)
                || !candidate.executionId().equals(step.executionId())
                || step.targetAgentId() == null) return 0;
        var scope = new PersonalWorkspaceExecutionService.OwnerScope(candidate.tenantId(),
                candidate.clientId(), candidate.ownerJiacn());
        var execution = executions.get(scope, candidate.executionId());
        if (execution == null || !"CONVERSATION".equals(execution.executionMode())
                || !Set.of("RESULT_COMMITTED", "FAILED", "INPUTS_REVOKED", "CANCELLED").contains(execution.state())
                || !candidate.executionId().equals(execution.executionId())
                || !Objects.equals(step.taskId(),execution.taskId())
                || !request.conversationId().equals(execution.conversationId())
                || !step.targetAgentId().equals(execution.targetAgentId())
                || execution.runId() == null) return 0;
        if(!liveScope(request,step,live))return 0;
        String terminal="RESULT_COMMITTED";
        if(repairLink&&!request.state().equals(execution.state()))return 0;
        if(!terminal.equals(execution.state()))return projectFailure(candidate,request,step,execution.state(),live);
        var resultView=skills.result(scope,candidate.executionId());
        Map<String,Object> manifest=ChatSkillResultFacts.verifiedResult(resultView,candidate.executionId());
        List<PersonalWorkspaceExecutionService.ConversationOutputInfo> outputs=executions.listConversationOutputs(scope,execution.executionId(),execution.runId());
        if(outputs==null)throw new IllegalStateException("Committed output catalogue unavailable");
        ChatSkillResultFacts.verifyArtifacts(manifest,outputs);
        int count = 0;
        Long lastAssetMessage = null;
        for (var output : outputs) {
            if (output == null || !candidate.executionId().equals(output.executionId())
                    || !safe(output.outputId()) || !safeMime(output.contentMimeType())
                    || output.sha256() == null || !output.sha256().matches("[0-9a-f]{64}")
                    || output.byteLength() < 0) throw new IllegalStateException("Untrusted output catalogue");
            String suffix = outputSuffix(scope, candidate.stepId(), output.outputId());
            String assetId = "ast_" + suffix;
            Asset prior = findCurrent(scope, request.conversationId(), assetId, true);
            if (prior != null) {
                if (!candidate.tenantId().equals(prior.tenantId()) || !candidate.ownerJiacn().equals(prior.ownerJiacn())
                        || !candidate.clientId().equals(prior.clientId()) || !request.conversationId().equals(prior.conversationId())
                        || !assetId.equals(prior.assetId()) || !candidate.stepId().equals(prior.stepId())
                        || !output.outputId().equals(prior.outputId())
                        || !candidate.executionId().equals(prior.executionId())
                        || !candidate.requestId().equals(prior.requestId())
                        || !execution.runId().equals(prior.runId())
                        || live.getLifecycleGeneration() != prior.generation()
                        || !output.sha256().equals(prior.sha256())
                        || output.byteLength() != prior.byteLength()
                        || !output.contentMimeType().equals(prior.mime()))
                    throw new IllegalStateException("Previously published output differs from committed bytes");
                continue;
            }
            // A previously terminal projection is repaired only after every existing
            // asset matches the native committed bytes. Never republish a missing asset.
            if (repairLink) throw new IllegalStateException("Committed projection asset is unavailable");
            long now = System.currentTimeMillis();
            String messageText = "已生成文件；可预览或保存到个人资料。";
            ChatMessageEntity message = new ChatMessageEntity().setConversationId(request.conversationId())
                    .setMessageType("ASSISTANT").setContent(messageText)
                    .setMetadata(JsonUtil.toJson(Map.of("requestId", candidate.requestId(),
                            "stepId", candidate.stepId(), "agentId", step.targetAgentId())))
                    .setJiacn(candidate.ownerJiacn()).setSyncStatus(WorkspaceConversationAccessService.reserved(live.getConversationScopeKey()) ? "EXCLUDED" : "PENDING")
                    .setConversationType("juyiting").setSenderType("agent")
                    .setSenderName("好汉");
            message.init4Creation();
            if (messages.insertScoped(candidate.tenantId(), candidate.clientId(), message) != 1
                    || message.getId() == null) throw new IllegalStateException("Unable to persist result message");
            lastAssetMessage = message.getId();
            String kind = IMAGES.contains(output.contentMimeType()) ? "image"
                    : AUDIO.contains(output.contentMimeType()) ? "audio" : "file";
            String partId = "part_" + suffix;
            int inserted = jdbc.update("""
                    INSERT INTO chat_conversation_asset (asset_id,tenant_id,owner_jiacn,client_id,
                      conversation_id,conversation_generation,request_id,step_id,execution_id,run_id,
                      output_id,message_id,part_id,kind,content_mime_type,sha256,byte_length,revision,created_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?)
                    """, assetId, candidate.tenantId(), candidate.ownerJiacn(), candidate.clientId(),
                    request.conversationId(), live.getLifecycleGeneration(), candidate.requestId(), candidate.stepId(),
                    candidate.executionId(), execution.runId(), output.outputId(), message.getId(), partId,
                    kind, output.contentMimeType(), output.sha256(), output.byteLength(), now);
            if (inserted != 1) throw new IllegalStateException("Unable to persist result asset");
            Map<String, Object> part = Map.of("partId", partId, "revision", "1", "kind", kind,
                    "state", "ready", "assetId", assetId, "mime", output.contentMimeType(),
                    "contentHash", output.sha256(), "byteLength", output.byteLength(),
                    "filename", Objects.requireNonNullElse(output.filename(), ""));
            Map<String, Object> frame = Map.of("type", "agent_message", "conversationId", request.conversationId(),
                    "requestId", candidate.requestId(), "messageId", Long.toString(message.getId()),
                    "senderType", "agent", "senderName", "好汉", "agentId", step.targetAgentId(),
                    "content", messageText, "parts", List.of(part));
            var event = new ChatConversationEventEntity().setEventId("mmd-result-" + suffix)
                    .setTenantId(candidate.tenantId()).setOwnerJiacn(candidate.ownerJiacn())
                    .setClientId(candidate.clientId()).setConversationId(request.conversationId())
                    .setConversationGeneration(live.getLifecycleGeneration()).setRequestId(candidate.requestId())
                    .setEventType("agent_message")
                    .setPayloadJson(JsonUtil.toJson(frame)).setOccurredAt(now);
            if (events.insertEvent(event) != 1 || event.getEventSequence() == null)
                throw new IllegalStateException("Unable to publish result event");
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                long generation = live.getLifecycleGeneration();
                var signal = new java.util.LinkedHashMap<String, Object>(frame);
                signal.put("eventId", event.getEventId());
                signal.put("eventSequence", Long.toString(event.getEventSequence()));
                signal.put("eventVersion", Long.toString(event.getEventSequence()));
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() {
                        broker.publishIfSubscribed(request.conversationId(), generation, () -> {
                            var current = conversations.findScopedById(candidate.tenantId(), candidate.ownerJiacn(), candidate.clientId(),
                                    request.conversationId());
                            return current != null && current.getDeletedAt() == null
                                    && Objects.equals(current.getLifecycleGeneration(), generation)
                                    && candidate.tenantId().equals(current.getTenantId());
                        }, signal);
                    }
                });
            }
            count++;
        }
        // File-only results have no separate final text: count the whole request once at its last new asset.
        if (!repairLink && inbox!=null && step.taskId()==null && lastAssetMessage!=null && manifest.get("data")==null) {
            finishPrivateTurn(candidate,request,step,"FINAL_PERSISTED",lastAssetMessage,(String)manifest.get("resultDigest"));
            indexReply(candidate,request,step,lastAssetMessage);
        }
        count+=projectData(candidate,request,step,live,manifest,repairLink);
        if (repairLink) {
            finalizeExecutionLink(candidate, terminal, System.currentTimeMillis());
            skills.markProjected(scope,candidate.executionId(),(String)manifest.get("resultDigest"));
            return 1; // Progress only; no new message, asset, event or provider request.
        }
        {
            finalizeExecutionLink(candidate, terminal, System.currentTimeMillis());
            // The source catalogue was checked against committed bytes and an immutable intent.
            // A later GET or SSE replay only reads this projection; it never starts execution.
            var stored = jdbc.update("""
                    UPDATE chat_interaction_step SET state=?,state_version=state_version+1,
                      updated_at=? WHERE step_id=? AND tenant_id=? AND owner_jiacn=? AND client_id=?
                      AND state='RUNNING' AND state_version=?
                    """, terminal, System.currentTimeMillis(), candidate.stepId(), candidate.tenantId(),
                    candidate.ownerJiacn(), candidate.clientId(), Long.parseLong(step.stateVersion()));
            if (stored != 1) throw new IllegalStateException("Unable to finalize step projection");
            var requestRow = events.findRequest(candidate.tenantId(), candidate.ownerJiacn(),
                    candidate.clientId(), candidate.requestId());
            if (requestRow == null || !"RUNNING".equals(requestRow.getAggregateState())
                    || !candidate.tenantId().equals(requestRow.getTenantId())
                    || !candidate.ownerJiacn().equals(requestRow.getOwnerJiacn())
                    || !candidate.clientId().equals(requestRow.getClientId())
                    || !candidate.requestId().equals(requestRow.getRequestId())
                    || !request.conversationId().equals(requestRow.getConversationId())
                    || events.updateRequestState(requestRow, terminal, System.currentTimeMillis()) != 1)
                throw new IllegalStateException("Unable to finalize request projection");
        }
        skills.markProjected(scope,candidate.executionId(),(String)manifest.get("resultDigest"));
        return count;
    }

    /** One deterministic data message for data-only or data+files. No empty asset and no inferred replacement. */
    private int projectData(Candidate c,ChatDeliberationService.RequestView request,ChatDeliberationService.StepView step,
            ChatConversationEntity live,Map<String,Object> manifest,boolean repair) {
        if(manifest.get("data")==null&&!((List<?>)manifest.get("artifacts")).isEmpty())return 0;
        // Keep the signed result intact; expose only the answer in events and on replay.
        Object data=manifest.get("data");
        ConversationProposal proposal=null;
        if(step.taskId()==null && "private".equals(live.getConversationScopeType()) && Integer.valueOf(2).equals(manifest.get("schemaVersion"))
                && data instanceof Map<?,?> result && result.keySet().equals(Set.of("answer","proposal")) && result.get("answer") instanceof String answer) {
            data=Map.of("answer",answer);
            if(!answer.isBlank() && request.userMessageId()!=null && !WorkspaceConversationAccessService.reserved(live.getConversationScopeKey())
                    && List.of().equals(manifest.get("artifacts")) && List.of().equals(manifest.get("inputReceipts"))
                    && List.of().equals(manifest.get("effectDependencies"))) proposal=ConversationProposal.read(result.get("proposal"));
        }
        String id="skill-result-"+digest(c.tenantId()+"\n"+c.clientId()+"\n"+c.ownerJiacn()+"\n"+c.executionId()).substring(0,40);
        var existing=jdbc.queryForList("SELECT payload_json FROM chat_conversation_event WHERE BINARY tenant_id=BINARY ? AND BINARY owner_jiacn=BINARY ? AND BINARY client_id=BINARY ? AND BINARY event_id=BINARY ? FOR UPDATE",
                c.tenantId(),c.ownerJiacn(),c.clientId(),id);
        if(!existing.isEmpty()) {
            if(existing.size()!=1)throw new IllegalStateException("Result message duplicate");
            var prior=ChatSkillSnapshotJson.object((String)existing.getFirst().get("payload_json"));
            if(!c.executionId().equals(prior.get("executionId"))||!manifest.get("resultDigest").equals(prior.get("resultDigest"))
                    ||!request.conversationId().equals(prior.get("conversationId"))||!c.requestId().equals(prior.get("requestId"))
                    ||!ChatSkillSnapshotJson.write(data).equals(ChatSkillSnapshotJson.write(prior.get("data"))))throw new IllegalStateException("Projected result differs");
            finishPrivateTurn(c,request,step,"FINAL_PERSISTED",Long.parseLong((String)prior.get("messageId")),(String)manifest.get("resultDigest"));
            return 0;
        }
        if(repair)throw new IllegalStateException("Result data message missing");
        String text=data==null?"执行结果已登记。":data instanceof Map<?,?> answer&&answer.size()==1&&answer.get("answer") instanceof String value
                ?value:ChatSkillSnapshotJson.write(data);
        var metadata=new java.util.LinkedHashMap<String,Object>();metadata.put("requestId",c.requestId());metadata.put("stepId",c.stepId());
        metadata.put("agentId",step.targetAgentId());metadata.put("executionId",c.executionId());metadata.put("resultDigest",manifest.get("resultDigest"));metadata.put("data",data);
        var stored=new java.util.LinkedHashMap<String,Object>(metadata);
        if(proposal!=null && "COMMISSION_CREATE".equals(proposal.kind())) {
            stored.put("replyToMessageId",request.userMessageId());
            stored.put("conversationProposal",proposal);
        }
        var message=new ChatMessageEntity().setConversationId(request.conversationId()).setMessageType("ASSISTANT").setContent(text)
                .setMetadata(JsonUtil.toJson(stored)).setJiacn(c.ownerJiacn()).setSyncStatus(WorkspaceConversationAccessService.reserved(live.getConversationScopeKey()) ? "EXCLUDED" : "PENDING").setConversationType("juyiting").setSenderType("agent").setSenderName("好汉");
        message.init4Creation();if(messages.insertScoped(c.tenantId(),c.clientId(),message)!=1||message.getId()==null)throw new IllegalStateException("Result message persistence failed");
        finishPrivateTurn(c,request,step,"FINAL_PERSISTED",message.getId(),(String)manifest.get("resultDigest"));
        indexReply(c,request,step,message.getId());
        var frame=new java.util.LinkedHashMap<String,Object>(metadata);frame.put("type","agent_message");frame.put("conversationId",request.conversationId());
        frame.put("messageId",Long.toString(message.getId()));frame.put("senderType","agent");frame.put("senderName","好汉");frame.put("content",text);frame.put("parts",List.of());
        var event=new ChatConversationEventEntity().setEventId(id).setTenantId(c.tenantId()).setOwnerJiacn(c.ownerJiacn()).setClientId(c.clientId())
                .setConversationId(request.conversationId()).setConversationGeneration(live.getLifecycleGeneration()).setRequestId(c.requestId())
                .setEventType("agent_message").setPayloadJson(JsonUtil.toJson(frame)).setOccurredAt(System.currentTimeMillis());
        if(events.insertEvent(event)!=1||event.getEventSequence()==null)throw new IllegalStateException("Result event persistence failed");
        if(TransactionSynchronizationManager.isSynchronizationActive()) {
            var signal=new java.util.LinkedHashMap<String,Object>(frame);signal.put("eventId",id);signal.put("eventSequence",Long.toString(event.getEventSequence()));signal.put("eventVersion",Long.toString(event.getEventSequence()));
            long generation=live.getLifecycleGeneration();TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {broker.publishIfSubscribed(request.conversationId(),generation,()->{
                    var current=conversations.findScopedById(c.tenantId(),c.ownerJiacn(),c.clientId(),request.conversationId());return current!=null&&current.getDeletedAt()==null
                            &&c.tenantId().equals(current.getTenantId())&&Objects.equals(generation,current.getLifecycleGeneration());},signal);}
            });
        }
        return 1;
    }

    private void indexReply(Candidate c,ChatDeliberationService.RequestView request,
            ChatDeliberationService.StepView step,long message) {
        if(inbox!=null && step.taskId()==null)inbox.append(new ChatPrivateInbox.Scope(c.tenantId(),c.ownerJiacn(),c.clientId()),
                Long.parseLong(request.conversationId()),Long.parseLong(request.conversationGeneration()),step.targetAgentId(),c.requestId(),message);
    }

    private boolean liveScope(ChatDeliberationService.RequestView request,
            ChatDeliberationService.StepView step,ChatConversationEntity live) {
        if(!request.conversationId().equals(String.valueOf(live.getId()))
                ||!request.conversationGeneration().equals(Long.toString(live.getLifecycleGeneration()))
                ||!Objects.equals(step.taskId(),live.getTaskId())||!"juyiting".equals(live.getConversationType()))return false;
        if(step.taskId()!=null)return "bounty".equals(live.getConversationScopeType())
                &&("task:"+step.taskId()).equals(live.getConversationScopeKey());
        if(!"private".equals(live.getConversationScopeType())||!step.targetAgentId().equals(live.getTargetAgentId())
                ||!(("agent:"+step.targetAgentId()).equals(live.getConversationScopeKey())
                    || WorkspaceConversationAccessService.draftKeyValid(live.getConversationScopeKey())))return false;
        try {return List.of(step.targetAgentId()).equals(JsonUtil.getMapper().readValue(live.getTargetAgentIds(),List.class));}
        catch(RuntimeException malformed){return false;}
    }

    /** PRIVATE has one native EXECUTE turn, not a second CHAT invocation. Its final message
     * and terminal state commit with the result projection, so HTTP/SSE replay can finish. */
    private void finishPrivateTurn(Candidate c,ChatDeliberationService.RequestView request,
            ChatDeliberationService.StepView step,String state,Long messageId,String resultDigest) {
        if(step.taskId()!=null)return;
        var turns=events.findTurnsByRequest(c.tenantId(),c.ownerJiacn(),c.clientId(),c.requestId());
        if(turns.size()!=1)throw new IllegalStateException("Private execution turn missing");
        var turn=events.lockTurn(c.tenantId(),c.ownerJiacn(),c.clientId(),turns.getFirst().getTurnId());
        if(turn==null||!"EXECUTE".equals(turn.getRoute())||!c.requestId().equals(turn.getRequestId())
                ||!request.requestRevision().equals(String.valueOf(turn.getRequestRevision()))
                ||!request.conversationId().equals(turn.getConversationId())
                ||!request.conversationGeneration().equals(String.valueOf(turn.getConversationGeneration()))
                ||!step.targetAgentId().equals(turn.getTargetAgentId()))throw new IllegalStateException("Private execution turn scope changed");
        if("FINAL_PERSISTED".equals(state)) {
            if(messageId==null||resultDigest==null)throw new IllegalStateException("Private result message missing");
            if(Set.of("FINAL_PERSISTED","PUBLISHED").contains(turn.getState())) {
                if(!messageId.equals(turn.getFinalMessageId())||!resultDigest.equals(turn.getFinalDigest()))throw new IllegalStateException("Private turn result differs");
                return;
            }
            if(events.persistFinal(turn,resultDigest,messageId,System.currentTimeMillis())!=1)throw new IllegalStateException("Private turn final CAS failed");
        } else if(!state.equals(turn.getState())&&events.updateTurnState(turn,state,"NATIVE_EXECUTION_"+state,System.currentTimeMillis())!=1)
            throw new IllegalStateException("Private turn terminal CAS failed");
    }

    /** Exact monotone link CAS follows the existing owner/root/conversation locks.
     * Native execution, immutable catalogue and assets have already been verified. */
    private void finalizeExecutionLink(Candidate candidate, String state, long now) {
        if (jdbc.update("""
                UPDATE chat_step_execution_link SET state=?,state_version=state_version+1,updated_at=?
                WHERE step_id=? AND tenant_id=? AND owner_jiacn=? AND client_id=?
                  AND execution_id=? AND state='RUNNING'
                """, state, now, candidate.stepId(), candidate.tenantId(), candidate.ownerJiacn(),
                candidate.clientId(), candidate.executionId()) != 1)
            throw new IllegalStateException("Unable to finalize exact execution link");
    }

    /** A confirmed execution terminal state is also a durable conversation fact, not an endless spinner.
     * Unknown transport outcomes are NOT candidates; no retry or provider operation occurs here. */
    private int projectFailure(Candidate candidate, ChatDeliberationService.RequestView request,
            ChatDeliberationService.StepView step, String executionState,ChatConversationEntity live) {
        var row = events.findRequest(candidate.tenantId(), candidate.ownerJiacn(), candidate.clientId(), candidate.requestId());
        if (row == null || !"RUNNING".equals(row.getAggregateState())) return 0; // Another consumer already projected it.
        if (!candidate.tenantId().equals(row.getTenantId()) || !candidate.ownerJiacn().equals(row.getOwnerJiacn())
                || !candidate.clientId().equals(row.getClientId()) || !candidate.requestId().equals(row.getRequestId())
                || !request.conversationId().equals(row.getConversationId())
                || !Objects.equals(live.getLifecycleGeneration(), row.getConversationGeneration())
                || !Objects.equals(Long.valueOf(request.requestRevision()), row.getRequestRevision()))
            throw new IllegalStateException("Failure request scope changed");
        String state = Set.of("INPUTS_REVOKED", "CANCELLED").contains(executionState) ? "CANCELLED" : "FAILED";
        long now = System.currentTimeMillis();
        finalizeExecutionLink(candidate, executionState, now);
        finishPrivateTurn(candidate,request,step,state,null,null);
        if (jdbc.update("""
                UPDATE chat_interaction_step SET state=?,state_version=state_version+1,updated_at=?
                WHERE step_id=? AND tenant_id=? AND owner_jiacn=? AND client_id=? AND state='RUNNING' AND state_version=?
                """, state, now, candidate.stepId(), candidate.tenantId(), candidate.ownerJiacn(), candidate.clientId(),
                Long.parseLong(step.stateVersion())) != 1 || events.updateRequestState(row, state, now) != 1)
            throw new IllegalStateException("Unable to finalize failed execution projection");
        var frame = new java.util.LinkedHashMap<String, Object>();
        frame.put("type", "execution_terminal"); frame.put("conversationId", request.conversationId());
        frame.put("requestId", candidate.requestId()); frame.put("requestRevision", request.requestRevision());
        frame.put("stepId", candidate.stepId()); frame.put("state", state);
        frame.put("stateVersion", Long.toString(row.getStateVersion() + 1));
        var event = new ChatConversationEventEntity().setEventId("mmd-terminal-" + outputSuffix(
                        new PersonalWorkspaceExecutionService.OwnerScope(candidate.tenantId(), candidate.clientId(), candidate.ownerJiacn()),
                        candidate.stepId(), "terminal"))
                .setTenantId(candidate.tenantId()).setOwnerJiacn(candidate.ownerJiacn()).setClientId(candidate.clientId())
                .setConversationId(request.conversationId()).setConversationGeneration(live.getLifecycleGeneration())
                .setRequestId(candidate.requestId()).setEventType("execution_terminal")
                .setPayloadJson(CanonicalContextJson.write(frame)).setOccurredAt(now);
        if (events.insertEvent(event) != 1 || event.getEventSequence() == null)
            throw new IllegalStateException("Unable to persist failed execution event");
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            frame.put("eventId", event.getEventId()); frame.put("eventSequence", Long.toString(event.getEventSequence()));
            frame.put("eventVersion", Long.toString(event.getEventSequence()));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    broker.publishIfSubscribed(request.conversationId(), live.getLifecycleGeneration(), () -> {
                        var current = conversations.findScopedById(candidate.tenantId(), candidate.ownerJiacn(), candidate.clientId(), request.conversationId());
                        return current != null && current.getDeletedAt() == null && candidate.tenantId().equals(current.getTenantId())
                                && candidate.ownerJiacn().equals(current.getJiacn()) && candidate.clientId().equals(current.getClientId())
                                && Objects.equals(current.getLifecycleGeneration(), live.getLifecycleGeneration());
                    }, frame);
                }
            });
        }
        return 1;
    }

    /** History is a projection of durable, live-generation source links, not model metadata. */
    @Transactional(readOnly = true)
    public Map<String, List<Part>> partsFor(PersonalWorkspaceExecutionService.OwnerScope owner,
            String conversationId) {
        return partsFor(owner, conversationId, null);
    }

    /** Restrict projection reads in SQL to the displayed message page, not all history. */
    @Transactional(readOnly = true)
    public Map<String, List<Part>> partsFor(PersonalWorkspaceExecutionService.OwnerScope owner,
            String conversationId, List<Long> messageIds) {
        if (owner == null || !safe(conversationId) || (messageIds != null && messageIds.isEmpty())) return Map.of();
        var arguments = new java.util.ArrayList<Object>();
        java.util.Collections.addAll(arguments, owner.tenantId(), owner.ownerJiacn(), owner.clientId(), conversationId);
        String messageFilter = "";
        if (messageIds != null) {
            messageFilter = " AND a.message_id IN (" + String.join(",", java.util.Collections.nCopies(messageIds.size(), "?")) + ") ";
            arguments.addAll(messageIds);
        }
        var rows = jdbc.query("""
                SELECT CAST(a.message_id AS CHAR),a.part_id,a.kind,a.asset_id,
                  a.content_mime_type,a.sha256,a.byte_length,a.revision,o.original_filename
                FROM chat_conversation_asset a
                JOIN chat_conversation c ON c.id=CAST(a.conversation_id AS UNSIGNED)
                  AND BINARY CAST(c.id AS CHAR)=BINARY a.conversation_id
                  AND c.deleted_at IS NULL AND c.lifecycle_generation=a.conversation_generation
                  AND BINARY c.tenant_id=BINARY a.tenant_id AND BINARY c.client_id=BINARY a.client_id
                  AND BINARY c.jiacn=BINARY a.owner_jiacn
                JOIN chat_message m ON m.id=a.message_id
                  AND BINARY m.tenant_id=BINARY a.tenant_id AND BINARY m.client_id=BINARY a.client_id
                  AND BINARY m.jiacn=BINARY a.owner_jiacn AND BINARY m.conversation_id=BINARY a.conversation_id
                LEFT JOIN agent_personal_workspace_execution_output o
                  ON BINARY o.tenant_id=BINARY a.tenant_id AND BINARY o.client_id=BINARY a.client_id
                  AND BINARY o.owner_jiacn=BINARY a.owner_jiacn
                  AND BINARY o.execution_id=BINARY a.execution_id AND BINARY o.output_id=BINARY a.output_id
                  AND o.output_state='COMMITTED' AND BINARY o.content_hash=BINARY a.sha256
                WHERE BINARY a.tenant_id=BINARY ? AND BINARY a.owner_jiacn=BINARY ?
                  AND BINARY a.client_id=BINARY ? AND BINARY a.conversation_id=BINARY ?
                """ + messageFilter + " ORDER BY a.message_id,a.created_at,a.part_id", (rs, n) -> Map.entry(rs.getString(1), new Part(rs.getString(2), rs.getString(3),
                "ready", rs.getString(4), rs.getString(5), Objects.requireNonNullElse(rs.getString(9), ""), Long.toString(rs.getLong(8)),
                rs.getString(6), rs.getLong(7))), arguments.toArray());
        Map<String, List<Part>> collected = new java.util.LinkedHashMap<>();
        for (var row : rows) collected.computeIfAbsent(row.getKey(), ignored -> new java.util.ArrayList<>())
                .add(row.getValue());
        var result = new java.util.LinkedHashMap<String, List<Part>>();
        collected.forEach((key, values) -> result.put(key, List.copyOf(values)));
        return Map.copyOf(result);
    }

    public record Part(String partId, String kind, String state, String assetId,
            String mime, String filename, String revision, String contentHash, long byteLength) { }

    /** Read only an exact owner/tenant/generation relation; caller still rechecks source bytes. */
    @Transactional(readOnly = true)
    public Asset find(PersonalWorkspaceExecutionService.OwnerScope owner, String conversationId, String assetId) {
        if (owner == null || !safe(conversationId) || !safe(assetId)) return null;
        return findCurrent(owner, conversationId, assetId, false);
    }

    /** Owner-scoped, read-only output -> asset mapping. Absent projection stays absent. */
    @Transactional(readOnly = true)
    public Asset findOutput(PersonalWorkspaceExecutionService.OwnerScope owner, String conversationId,
            String requestId, String stepId, String executionId, String runId, String outputId) {
        if (owner == null || !safe(conversationId) || !safe(requestId) || !safe(stepId)
                || !safe(executionId) || !safe(runId) || !safe(outputId)) return null;
        var asset = findCurrent(owner, conversationId, "ast_" + outputSuffix(owner, stepId, outputId), false);
        if (asset == null || !owner.tenantId().equals(asset.tenantId())
                || !owner.ownerJiacn().equals(asset.ownerJiacn()) || !owner.clientId().equals(asset.clientId())
                || !conversationId.equals(asset.conversationId()) || !requestId.equals(asset.requestId())
                || !stepId.equals(asset.stepId()) || !executionId.equals(asset.executionId())
                || !runId.equals(asset.runId()) || !outputId.equals(asset.outputId())) return null;
        return asset;
    }

    private static String outputSuffix(PersonalWorkspaceExecutionService.OwnerScope owner,
            String stepId, String outputId) {
        return digest(owner.tenantId() + "\n" + owner.ownerJiacn() + "\n" + owner.clientId()
                + "\n" + stepId + "\n" + outputId).substring(0, 32);
    }

    // After locking the conversation, use a current locking read rather than an
    // earlier repeatable-read snapshot. Concurrent relays must observe the first
    // committed projection instead of attempting another message/asset insert.
    private Asset findCurrent(PersonalWorkspaceExecutionService.OwnerScope owner,
            String conversationId, String assetId, boolean lock) {
        List<Asset> found = jdbc.query("""
                SELECT a.asset_id,a.tenant_id,a.owner_jiacn,a.client_id,a.conversation_id,
                  a.conversation_generation,a.request_id,a.step_id,a.execution_id,a.run_id,a.output_id,
                  a.message_id,a.part_id,a.kind,a.content_mime_type,a.sha256,a.byte_length,a.revision
                FROM chat_conversation_asset a
                JOIN chat_conversation c ON c.id=CAST(a.conversation_id AS UNSIGNED)
                  AND BINARY CAST(c.id AS CHAR)=BINARY a.conversation_id
                  AND c.deleted_at IS NULL AND c.lifecycle_generation=a.conversation_generation
                  AND BINARY c.tenant_id=BINARY a.tenant_id AND BINARY c.client_id=BINARY a.client_id
                  AND BINARY c.jiacn=BINARY a.owner_jiacn
                JOIN chat_message m ON m.id=a.message_id
                  AND BINARY m.tenant_id=BINARY a.tenant_id AND BINARY m.client_id=BINARY a.client_id
                  AND BINARY m.jiacn=BINARY a.owner_jiacn AND BINARY m.conversation_id=BINARY a.conversation_id
                WHERE a.asset_id=? AND BINARY a.asset_id=BINARY ?
                  AND BINARY a.tenant_id=BINARY ? AND BINARY a.owner_jiacn=BINARY ?
                  AND BINARY a.client_id=BINARY ? AND BINARY a.conversation_id=BINARY ?
                """ + (lock ? " FOR UPDATE" : ""), (rs,n) -> new Asset(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),
                rs.getString(5),rs.getLong(6),rs.getString(7),rs.getString(8),rs.getString(9),
                rs.getString(10),rs.getString(11),Long.toString(rs.getLong(12)),rs.getString(13),
                rs.getString(14),rs.getString(15),rs.getString(16),rs.getLong(17),rs.getLong(18)),
                assetId,assetId,owner.tenantId(),owner.ownerJiacn(),owner.clientId(),conversationId);
        return found.size() == 1 ? found.getFirst() : null;
    }

    private static boolean safe(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}");
    }
    private static boolean safeMime(String value) {
        return value != null && value.matches("[a-z0-9.+-]+/[a-z0-9.+-]+");
    }
    private static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
