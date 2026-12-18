package cn.jia.agent.service.impl;

import cn.jia.agent.config.PersonalWorkspaceExecutionProperties;
import cn.jia.agent.dao.AgentRuntimeDao;
import cn.jia.agent.dao.AgentTaskWorkItemDao;
import cn.jia.agent.dao.PersonalWorkspaceDao;
import cn.jia.agent.dao.PersonalWorkspaceExecutionDao;
import cn.jia.agent.dao.ControlledImageExecutionSourceV3Dao;
import cn.jia.agent.dao.ControlledImageBridgeOperationDao;
import cn.jia.agent.dao.PersonalWorkspaceTaskLinkDao;
import cn.jia.agent.entity.AgentRuntimeEntity;
import cn.jia.agent.entity.AgentTaskArtifactPublishDTO;
import cn.jia.agent.entity.AgentTaskArtifactViewDTO;
import cn.jia.agent.entity.AgentTaskFormalDeliveryItemDTO;
import cn.jia.agent.entity.AgentTaskFormalDeliverySubmitDTO;
import cn.jia.agent.entity.AgentTaskFormalDeliveryViewDTO;
import cn.jia.agent.entity.AgentTaskMetaEntity;
import cn.jia.agent.entity.AgentTaskWorkItemEntity;
import cn.jia.agent.entity.AgentWorkItemLeaseCommandDTO;
import cn.jia.agent.entity.AgentWorkItemLeaseDTO;
import cn.jia.agent.entity.PersonalWorkspaceExecutionEntity;
import cn.jia.agent.entity.ControlledImageExecutionSourceV3Entity;
import cn.jia.agent.entity.PersonalWorkspaceExecutionInputEntity;
import cn.jia.agent.entity.PersonalWorkspaceExecutionOutputEntity;
import cn.jia.agent.entity.PersonalWorkspaceFileEntity;
import cn.jia.agent.entity.PersonalWorkspaceVersionEntity;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import cn.jia.agent.security.AgentRuntimeAuthentication;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
import org.springframework.security.core.context.SecurityContextHolder;
import cn.jia.agent.service.ControlledImageFollowupAuthorityService;
import cn.jia.agent.service.AgentTaskExecutionGrantService;
import cn.jia.agent.service.AgentWorkItemLeaseService;
import cn.jia.agent.service.AgentTaskArtifactService;
import cn.jia.agent.service.AgentTaskFormalDeliveryService;
import cn.jia.agent.service.AgentTaskMutationTransaction;
import cn.jia.agent.service.AgentTaskStateService;
import cn.jia.agent.entity.AgentTaskStateTransitionDTO;
import cn.jia.agent.exception.AgentTaskCollaborationException;
import cn.jia.agent.exception.AgentTaskStateException;
import cn.jia.chat.service.WorkspaceConversationAccessService;
import cn.jia.agent.service.PersonalWorkspaceStorage;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Owner-scoped runtime bridge. PRIVATE executions have no task-root side effect; TASK executions
 * hold a real existing work-item lease but remain distinct from artifacts and formal delivery.
 * A runtime-authenticated client polls its durable queue; browser responses never contain a lease.
 */
@Named
public class PersonalWorkspaceExecutionServiceImpl implements PersonalWorkspaceExecutionService,cn.jia.agent.service.SkillExecutionService {
    private static final String INTERNAL_PREFIX = "/internal/agent/tasks/";
    private static final String RUNTIME_FAILURE_CODE = "AGENT_DELIVERY_FAILED";
    private static final String RUNTIME_FAILURE_MESSAGE = "Agent 未能完成本次交付，请调整需求后重新创建执行。";
    /** Matches the runtime bridge manifest limit; every input remains independently owner-scoped and version-pinned. */
    private static final int MAX_EXECUTION_INPUTS = 128;
    private static final long TASK_LEASE_DURATION_MILLIS = 900_000L;
    /** Security fence lease, renewable by the same authenticated runtime, not a performance timeout. */
    private static final long CONVERSATION_LEASE_MILLIS = 900_000L;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final ObjectMapper V3_JSON=JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    @Value("${jia.agent.conversation-execution.enabled:false}")
    private boolean conversationExecutionEnabled;
    // A rollout decision only at INSERT: polling/replay must use the persisted pair, not this flag.
    @Value("${jia.agent.conversation-execution.metered-capture-enabled:false}")
    private boolean meteredCaptureEnabled;
    @Value("${jia.agent.conversation-execution.local-artifact-metering-profile-sha256:}")
    private String localArtifactMeteringProfile;

    /** Source materials are a fixed bridge contract and never inherit the output allow-list. */
    private static final Set<String> SUPPORTED_INPUT_MIME_TYPES = Set.of(
            "image/png", "image/jpeg", "text/plain", "text/markdown", "text/html", "application/json", "application/pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation");
    /** Every runtime output type is independently configuration-gated; input support does not enable output. */
    private static final Set<String> SUPPORTED_OUTPUT_MIME_TYPES = Set.of(
            "text/plain", "text/markdown", "text/html", "application/json", "image/png", "image/jpeg", "application/pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation");
    private static final Map<String, String> EXTENSIONS = Map.of(
            "image/png", ".png", "image/jpeg", ".jpg", "text/plain", ".txt", "text/markdown", ".md", "text/html", ".html", "application/json", ".json", "application/pdf", ".pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document", ".docx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ".xlsx",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation", ".pptx");
    private DispatchCaptureBinding dispatchCapture;
    @Autowired public void setDispatchCapture(DispatchCaptureBinding source){dispatchCapture=Objects.requireNonNull(source);}
    private QuotedInitialActionAdmission initialActions;
    @Autowired public void setInitialActions(QuotedInitialActionAdmission value){initialActions=Objects.requireNonNull(value);}
    private cn.jia.task.scheduling.ScheduleService effectScheduler;
    @Autowired(required=false)
    public void setEffectScheduler(@org.springframework.context.annotation.Lazy cn.jia.task.scheduling.ScheduleService scheduler) {
        this.effectScheduler=scheduler;
    }
    private cn.jia.agent.service.NativeConversationWorkDiscovery workDiscovery;
    @Autowired
    public void setNativeWorkDiscovery(cn.jia.agent.service.NativeConversationWorkDiscovery workDiscovery) {
        this.workDiscovery=Objects.requireNonNull(workDiscovery);
    }
    private org.springframework.context.ApplicationEventPublisher projectionEvents;
    @Autowired
    public void setProjectionEvents(org.springframework.context.ApplicationEventPublisher publisher) {
        this.projectionEvents = Objects.requireNonNull(publisher);
    }

    // Never invoke Chat/storage work while holding the execution transaction's locks.
    void signalProjectionAfterCommit(PersonalWorkspaceExecutionEntity execution) {
        if (projectionEvents == null || !"CONVERSATION".equals(execution.getExecutionMode())
                || !Objects.equals(6, execution.getExecutionProtocolVersion())
                || !Set.of("RESULT_COMMITTED", "FAILED", "INPUTS_REVOKED", "CANCELLED")
                        .contains(execution.getExecutionState())
                || !TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) return;
        var hint = new cn.jia.agent.entity.WorkspaceExecutionProjectionHint(execution.getTenantId(),
                execution.getClientId(), execution.getOwnerJiacn(), execution.getExecutionId());
        TransactionSynchronizationManager.registerSynchronization(new org.springframework.transaction.support.TransactionSynchronization() {
            @Override public void afterCommit() {
                try { projectionEvents.publishEvent(hint); }
                catch (RuntimeException unavailable) {
                    org.slf4j.LoggerFactory.getLogger(PersonalWorkspaceExecutionServiceImpl.class)
                            .warn("Result projection hint unavailable; durable compensation retained ({})",
                                    unavailable.getClass().getSimpleName());
                }
            }
        });
    }

    private final PersonalWorkspaceExecutionDao executions;
    private final PersonalWorkspaceDao workspace;
    private final PersonalWorkspaceTaskLinkDao taskLinks;
    private final AgentRuntimeDao runtimes;
    private final PersonalWorkspaceStorage storage;
    private final PersonalWorkspaceWriteService writes;
    private final Set<String> executionMimeTypes;
    private final boolean executionAvailable;
    /** Shared Chat lifecycle authority for both PRIVATE and TASK native executions. */
    private WorkspaceConversationAccessService conversationAccess;
    private cn.jia.agent.service.AgentService nativeAgentAuthority;
    @Autowired public void setNativeAgentAuthority(cn.jia.agent.service.AgentService authority) {this.nativeAgentAuthority=Objects.requireNonNull(authority);}
    private void requirePrivateAgent(OwnerScope scope,String agentId) {
        if(nativeAgentAuthority==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
        try { nativeAgentAuthority.requireApiKeyOwnedAgentForUpdate(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),agentId); }
        catch (AgentServiceImpl.AgentBizException denied) { throw failure(Reason.GRANT_REVOKED); }
    }
    private AgentTaskWorkItemDao workItems;
    private AgentWorkItemLeaseService leases;
    /** TASK publication is opt-in only when all authoritative artifact/formal-delivery boundaries exist. */
    private AgentTaskArtifactService taskArtifacts;
    private AgentTaskFormalDeliveryService formalDeliveries;
    private AgentTaskMutationTransaction taskMutations;
    private AgentTaskExecutionGrantService conversationGrants;
    private AgentTaskProviderCostConsentServiceImpl controlledConsents;
    private ControlledImageFollowupAuthorityService followupAuthority;
    private ControlledImageExecutionSourceV3Dao followupSources;
    private ControlledImageBridgeOperationDao initialControlledOperations;
    @Autowired(required=false)
    public void setControlledImageFollowupV3(ControlledImageFollowupAuthorityService authority,
            ControlledImageExecutionSourceV3Dao sources) { this.followupAuthority=authority;this.followupSources=sources; }
    @Autowired(required=false)
    public void setInitialControlledImageV3(ControlledImageBridgeOperationDao operations) {
        this.initialControlledOperations=operations;
    }

    @Autowired(required = false)
    public void setControlledConsentLifecycle(AgentTaskProviderCostConsentServiceImpl consents) {
        this.controlledConsents=consents;
    }

    @Autowired(required = false)
    public void setConversationAdmission(AgentTaskExecutionGrantService grants,
            AgentTaskMutationTransaction transactions) {
        this.conversationGrants = Objects.requireNonNull(grants);
        this.taskMutations = Objects.requireNonNull(transactions);
    }
    private cn.jia.agent.service.NativeTextFileRuntimeLookup textFiles;
    @Autowired(required=false)
    public void setNativeTextFileRuntime(cn.jia.agent.service.NativeTextFileRuntimeLookup lookup) { this.textFiles=lookup; }
    private AgentRuntimeAuthenticationService runtimeAuthentication;

    @Autowired
    public void setRuntimeAuthentication(AgentRuntimeAuthenticationService authentication) {
        this.runtimeAuthentication=Objects.requireNonNull(authentication,"runtimeAuthentication");
    }

    /** Native filter identity is re-fenced at the commit phase, not across source storage I/O.
     * Missing, user and legacy key principals are never alternative execution lanes. */
    private org.springframework.security.core.Authentication nativeAuthentication(RuntimeScope scope) {
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof AgentRuntimeAuthentication) || runtimeAuthentication==null)
            throw failure(Reason.NOT_FOUND);
        var expected=new AgentRuntimeAuthentication.Scope(scope.tenantId(),scope.clientId(),scope.executorOwnerJiacn(),
                scope.agentId(),scope.runtimeInstanceId());
        if (!expected.equals(AgentRuntimeAuthenticationService.requireProof(authentication).scope()))
            throw failure(Reason.NOT_FOUND);
        return authentication;
    }

    private <T> T nativeMutation(RuntimeScope scope, java.util.function.Supplier<T> operation) {
        return runtimeAuthentication.withNativeFence(nativeAuthentication(scope),operation);
    }

    private AgentTaskStateService taskStates;

    @Autowired(required = false)
    public void setTaskStateService(AgentTaskStateService taskStates) {
        this.taskStates = Objects.requireNonNull(taskStates, "taskStates");
    }

    @Inject
    public PersonalWorkspaceExecutionServiceImpl(PersonalWorkspaceExecutionDao executions,
            PersonalWorkspaceDao workspace, PersonalWorkspaceTaskLinkDao taskLinks,
            AgentRuntimeDao runtimes, PersonalWorkspaceStorage storage,
            PersonalWorkspaceWriteService writes, PersonalWorkspaceExecutionProperties properties) {
        this.executions = Objects.requireNonNull(executions, "executions");
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.taskLinks = Objects.requireNonNull(taskLinks, "taskLinks");
        this.runtimes = Objects.requireNonNull(runtimes, "runtimes");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.writes = Objects.requireNonNull(writes, "writes");
        this.executionMimeTypes = allowedMimeTypes(properties);
        long maxOutputBytes = storage.maxContentBytes();
        this.executionAvailable = maxOutputBytes >= 1 && maxOutputBytes <= 9_007_199_254_740_991L;
    }

    @Autowired(required = false)
    public void setTaskExecutionDependencies(WorkspaceConversationAccessService conversationAccess,
            AgentTaskWorkItemDao workItems, AgentWorkItemLeaseService leases) {
        this.conversationAccess = Objects.requireNonNull(conversationAccess, "conversationAccess");
        this.workItems = Objects.requireNonNull(workItems, "workItems");
        this.leases = Objects.requireNonNull(leases, "leases");
    }

    @Autowired(required = false)
    public void setTaskPublicationDependencies(AgentTaskArtifactService taskArtifacts,
            AgentTaskFormalDeliveryService formalDeliveries,
            AgentTaskMutationTransaction taskMutations) {
        this.taskArtifacts = Objects.requireNonNull(taskArtifacts, "taskArtifacts");
        this.formalDeliveries = Objects.requireNonNull(formalDeliveries, "formalDeliveries");
        this.taskMutations = Objects.requireNonNull(taskMutations, "taskMutations");
    }

    @Override
    public ConversationOutput readConversationOutput(OwnerScope scope,String executionId,String runId,String outputId) {
        // Remaining byte[] consumers are migrated separately; never bypass their storage ceiling.
        var prepared=prepareOwnerOutputs(scope,executionId,runId,outputId);
        var output=prepared.outputs().getFirst();var stored=output.stored();
        var content=storage.read(storageScope(scope),stored.storageUri(),stored.sha256(),stored.byteLength(),stored.mimeType());
        requireOwnerOutputsUnchanged(prepared,prepareOwnerOutputs(scope,executionId,runId,outputId));
        return new ConversationOutput(output.executionId(),output.outputId(),output.filename(),
                stored.mimeType(),stored.sha256(),stored.byteLength(),content.content());
    }

    @Override
    public ConversationDownload openConversationOutput(OwnerScope scope,String executionId,String runId,String outputId) {
        var prepared=prepareOwnerOutputs(scope,executionId,runId,outputId);
        var output=prepared.outputs().getFirst();var stored=output.stored();
        var stream=storage.openStream(storageScope(scope),stored.storageUri(),stored.sha256(),stored.byteLength(),stored.mimeType());
        try {
            // Authority or immutable output replacement during disk I/O must not leak a descriptor or bytes.
            requireOwnerOutputsUnchanged(prepared,prepareOwnerOutputs(scope,executionId,runId,outputId));
            return new ConversationDownload(output.executionId(),output.outputId(),output.filename(),
                    stored.mimeType(),stored.sha256(),stored.byteLength(),stream);
        } catch (RuntimeException | Error rejected) {
            try { stream.close(); } catch (java.io.IOException closeFailure) { rejected.addSuppressed(closeFailure); }
            throw rejected;
        }
    }

    /** No browser-provided URIs. Verify one descriptor at a time, outside this service's root locks. */
    @Override
    public List<ConversationOutputInfo> listConversationOutputs(OwnerScope scope,String executionId,String runId) {
        var prepared=prepareOwnerOutputs(scope,executionId,runId,null);
        for(var output:prepared.outputs()) {
            var stored=output.stored();
            try(var verified=storage.openStream(storageScope(scope),stored.storageUri(),stored.sha256(),stored.byteLength(),stored.mimeType())) {
                // openStream verifies exact bytes before returning; no second hash or byte array here.
            } catch(java.io.IOException failure) { throw failure(Reason.STORAGE_UNAVAILABLE); }
        }
        requireOwnerOutputsUnchanged(prepared,prepareOwnerOutputs(scope,executionId,runId,null));
        return prepared.outputs().stream().map(output -> new ConversationOutputInfo(output.executionId(),
                output.outputId(),output.stored().mimeType(),output.stored().sha256(),output.stored().byteLength(),
                prepared.replacement(),Objects.requireNonNullElse(output.filename(), ""))).toList();
    }

    private record OwnerOutputs(NativeExecutionBinding execution,List<PreparedNativeOutput> outputs,
            OutputReplacement replacement) { }

    private static void requireOwnerOutputsUnchanged(OwnerOutputs before,OwnerOutputs after) {
        if(!before.equals(after)) throw failure(Reason.OUTPUT_CONFLICT);
    }

    private OwnerOutputs prepareOwnerOutputs(OwnerScope scope,String executionId,String runId,String outputId) {
        if(outputId!=null)id(outputId,"outputId",100);
        return withOwnerConversationRoot(scope,executionId,runId,locked->{
                    var row=locked;
                    if(!Set.of("OUTPUT_COMMITTED","RESULT_COMMITTED").contains(row.getExecutionState()))throw failure(Reason.NOT_FOUND);
                    requireOwnerCommittedConversationAuthority(scope,row);
                    requireCurrentControlledConversationAccess(scope,row);
                    List<PersonalWorkspaceExecutionOutputEntity> outputs;
                    if(outputId==null)outputs=executions.lockOutputs(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),row.getExecutionId());
                    else {
                        var output=executions.lockOutput(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),row.getExecutionId(),outputId);
                        if(output==null)throw failure(Reason.NOT_FOUND);
                        outputs=List.of(output);
                    }
                    if(outputs==null||outputs.isEmpty()&&!resultProtocol(row))throw failure(Reason.NOT_FOUND);
                    var prepared=new ArrayList<PreparedNativeOutput>(outputs.size());
                    for(var output:outputs) {
                        if(output==null||!same(row.getExecutionId(),output.getExecutionId())
                                ||!same(scope.ownerJiacn(),output.getOwnerJiacn())
                                ||!"CONVERSATION".equals(output.getOutputPurpose())||!"COMMITTED".equals(output.getOutputState())
                                ||output.getWorkspaceFileId()!=null||output.getArtifactId()!=null||output.getFormalDeliveryId()!=null
                                ||output.getByteLength()==null||output.getByteLength()<0||!sha(output.getContentHash()))throw failure(Reason.NOT_FOUND);
                        id(output.getOutputId(),"outputId",100);
                        if(outputId!=null&&!same(outputId,output.getOutputId()))throw failure(Reason.NOT_FOUND);
                        if(!resultProtocol(row))validMime(output.getContentMimeType());
                        prepared.add(preparedOutput(output));
                    }
                    return new OwnerOutputs(nativeExecutionBinding(locked),List.copyOf(prepared),
                            outputId==null?committedOutputReplacement(scope,locked,outputs.size()):null);
                });
    }

    /** Owner reads and projection share TASK -> conversation -> execution, or just
     * conversation -> execution for PRIVATE. Historical completed rows remain readable,
     * but this boundary cannot execute, replay or upgrade their protocol. */
    private <T> T withOwnerConversationRoot(OwnerScope scope,String executionId,String runId,
            java.util.function.Function<PersonalWorkspaceExecutionEntity,T> action) {
        return withOwnerConversationRoot(scope,executionId,runId,true,action);
    }
    private <T> T withOwnerConversationRoot(OwnerScope scope,String executionId,String runId,boolean requireAssignment,
            java.util.function.Function<PersonalWorkspaceExecutionEntity,T> action) {
        validateOwnerScope(scope);id(executionId,"executionId",100);id(runId,"runId",100);
        if(conversationAccess==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
        var candidate=executions.find(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),executionId);
        if(candidate==null||!"CONVERSATION".equals(candidate.getExecutionMode())
                ||!same(runId,candidate.getRunId()))throw failure(Reason.NOT_FOUND);
        java.util.function.Supplier<T> inConversation=()->conversationAccess.withLockedAccessible(
                new WorkspaceConversationAccessService.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn()),
                candidate.getConversationId(),access->{
                    var row=executions.lock(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),executionId);
                    if(row==null||!same(runId,row.getRunId())||!"CONVERSATION".equals(row.getExecutionMode())
                            ||!Objects.equals(candidate.getTaskId(),row.getTaskId())
                            ||!Objects.equals(candidate.getBusinessScope(),row.getBusinessScope())
                            ||!Objects.equals(candidate.getConversationId(),row.getConversationId())
                            ||!Objects.equals(candidate.getTargetAgentId(),row.getTargetAgentId())
                            ||!Objects.equals(candidate.getAssignmentRevision(),row.getAssignmentRevision()))throw failure(Reason.NOT_FOUND);
                    requireSkillConversationScope(access,row);
                    if(Objects.equals(6,row.getExecutionProtocolVersion())) {
                        var snapshot=skillMap(skillRow(scope,executionId,false).getSnapshotJson());
                        var frozen=nativeScope(snapshot);
                        if(!Objects.equals(frozen.kind(),row.getBusinessScope())||!Objects.equals(frozen.taskId(),row.getTaskId())
                                ||!same(frozen.conversationId(),row.getConversationId())
                                ||access.lifecycleGeneration()!=nativeGeneration(snapshot))throw failure(Reason.NOT_FOUND);
                    }
                    return action.apply(row);
                });
        if(Objects.equals(6,candidate.getExecutionProtocolVersion())&&"PRIVATE".equals(candidate.getBusinessScope())) {
            if(candidate.getTaskId()!=null||candidate.getTaskGrantId()!=null||candidate.getTaskGrantVersion()!=null
                    ||candidate.getAssignmentRevision()!=null)throw failure(Reason.NOT_FOUND);
            return inConversation.get();
        }
        if(taskMutations==null||candidate.getTaskId()==null)throw failure(Reason.NOT_FOUND);
        return taskMutations.executeWithLockedTaskRootInOwnerScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),
                candidate.getTaskId(),root->{
                    // Cancelling an accepted execution remains valid after reassignment. The task
                    // transaction already authenticates owner/root; reads retain assignment binding.
                    if(requireAssignment)requireConversationRootBinding(root,scope,candidate.getTaskId(),candidate.getTargetAgentId(),candidate.getAssignmentRevision());
                    return inConversation.get();
                });
    }

    /** Read-only lineage from the admission's immutable input digest, beneath the existing owner root.
     * No source bytes, runtime readiness, Provider or personal-file write is needed to read an edit. */
    private OutputReplacement committedOutputReplacement(OwnerScope scope,
            PersonalWorkspaceExecutionEntity execution,int outputCount) {
        if (!Objects.equals(3,execution.getExecutionProtocolVersion())
                || !"EDIT_IMAGE".equals(execution.getPermittedOperation())) return null;
        if (followupSources==null || outputCount!=1) throw failure(Reason.GRANT_REVOKED);
        var source=verifiedV3SourceRows(scope,execution).getFirst();
        // Editing an uploaded workspace image does not replace any earlier conversation result.
        if (!"CURRENT_CONVERSATION_ASSET".equals(source.getSourceKind())) return null;
        if (!same(execution.getConversationId(),source.getConversationId())
                || same(execution.getExecutionId(),source.getProducerExecutionId()))
            throw failure(Reason.GRANT_REVOKED);
        id(source.getProducerRequestId(),"requestId",100);
        id(source.getProducerStepId(),"stepId",100);
        id(source.getProducerOutputId(),"outputId",100);
        return new OutputReplacement(source.getProducerRequestId(),source.getProducerStepId(),
                source.getProducerOutputId(),source.getContentSha256());
    }

    private void requireOwnerCommittedConversationAuthority(OwnerScope scope,PersonalWorkspaceExecutionEntity row) {
        if(resultProtocol(row)) {
            requireSkillConversationAccess(scope,row);
            if(Objects.equals(4,row.getExecutionProtocolVersion())&&(!"RESULT_COMMITTED".equals(row.getExecutionState())
                    ||!"COMPLETE".equals(skillRow(scope,row.getExecutionId(),false).getPhase())))throw failure(Reason.NOT_FOUND);
            return;
        }
        if (!Objects.equals(3,row.getExecutionProtocolVersion())) {
            requireConversationGrant(scope,row,"EXISTING_RUN",null);
            return;
        }
        if (followupAuthority==null) throw failure(Reason.CAPABILITY_UNAVAILABLE);
        try {
            var proof=followupAuthority.committedResultAuthority(new ControlledImageFollowupAuthorityService.Scope(
                    scope.tenantId(),scope.clientId(),scope.ownerJiacn()),row.getTaskId(),row.getRunId());
            if (proof==null || !same(row.getExecutionId(),proof.executionId())
                    || !same(row.getTargetAgentId(),proof.targetAgentId())
                    || !same(row.getPermittedOperation(),proof.operation())
                    || !same(row.getRuntimeInputSnapshotDigest(),proof.inputSnapshotDigest()))
                throw failure(Reason.GRANT_REVOKED);
        } catch (RuntimeException denied) { throw failure(Reason.GRANT_REVOKED); }
    }

    private static void requireConversationRoot(AgentTaskMetaEntity root,OwnerScope scope,
            String taskId,String agentId,Long assignmentRevision) {
        requireConversationRootBinding(root,scope,taskId,agentId,assignmentRevision);
        if ("cancelled".equals(root.getRewardStatus())) throw failure(Reason.GRANT_REVOKED);
    }

    /** Historical committed output reads retain the owner/task binding and current Chat ACL,
     * but cancellation revokes execution authority, not access to already committed bytes. */
    private static void requireConversationRootBinding(AgentTaskMetaEntity root,OwnerScope scope,
            String taskId,String agentId,Long assignmentRevision) {
        if (root==null || !same(taskId,root.getTaskId())
                || !same(scope.tenantId(),root.getTenantId()) || !same(scope.clientId(),root.getClientId())
                || !same(scope.ownerJiacn(),root.getOwnerJiacn())
                || !same(agentId,root.getAssignedAgentId())
                || assignmentRevision==null || assignmentRevision<0
                || root.getTaskVersion()==null || root.getTaskVersion()<assignmentRevision)
            throw failure(Reason.GRANT_REVOKED);
    }

    private AgentTaskExecutionGrantService.Admission requireConversationGrant(
            OwnerScope scope,PersonalWorkspaceExecutionEntity execution,String purpose,String runtimeInstanceId) {
        if (conversationGrants==null || !"CONVERSATION".equals(execution.getExecutionMode())
                || !same(scope.tenantId(),execution.getTenantId()) || !same(scope.clientId(),execution.getClientId())
                || !same(scope.ownerJiacn(),execution.getOwnerJiacn()) || execution.getTaskGrantId()==null
                || execution.getTaskGrantVersion()==null || execution.getAssignmentRevision()==null
                || execution.getPermittedOperation()==null) throw failure(Reason.NOT_FOUND);
        try {
            var grantScope=new AgentTaskExecutionGrantService.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn());
            if(Objects.equals(3,execution.getExecutionProtocolVersion())) {
                if(followupAuthority==null||runtimeInstanceId==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
                String authorityPurpose=switch(purpose) {
                    case "EXISTING_RUN" -> "EXISTING_RUN";
                    case "RESULT" -> "RESULT";
                    case "RESULT_RECOVERY" -> "RESULT_RECOVERY";
                    case "FAILURE" -> "FAILURE";
                    default -> "COMMAND";
                };
                var exact=followupAuthority.runtimeAuthority(new ControlledImageFollowupAuthorityService.RuntimeScope(
                        scope.tenantId(),scope.clientId(),scope.ownerJiacn(),execution.getTargetAgentId(),runtimeInstanceId),
                        execution.getTaskId(),execution.getRunId(),authorityPurpose);
                if(exact==null||!same(execution.getExecutionId(),exact.executionId())
                        ||!same(execution.getPermittedOperation(),exact.operation())
                        ||!same(execution.getRuntimeInputSnapshotDigest(),exact.inputSnapshotDigest()))
                    throw failure(Reason.GRANT_REVOKED);
                return new AgentTaskExecutionGrantService.Admission(execution.getTaskGrantId(),
                        execution.getTaskGrantVersion(),execution.getAssignmentRevision(),
                        execution.getTargetAgentId(),execution.getPermittedOperation(),true);
            }
            boolean textFile = "GENERATE_TEXT_FILE".equals(execution.getPermittedOperation());
            boolean skillExecution=Objects.equals(6,execution.getExecutionProtocolVersion())&&"EXECUTE_SKILL".equals(execution.getPermittedOperation());
            if (textFile && (execution.getControlledConsentId()!=null || !"text/plain".equals(execution.getOutputContentMimeType())))
                throw failure(Reason.GRANT_REVOKED);
            var admission=execution.getControlledConsentId()==null
                    ? conversationGrants.admit(grantScope,execution.getTaskId(),execution.getTaskGrantId(),
                        execution.getTaskGrantVersion(),execution.getAssignmentRevision(),
                        execution.getTargetAgentId(),execution.getPermittedOperation(),!textFile&&!skillExecution)
                    : conversationGrants.admitControlled(grantScope,execution.getTaskId(),execution.getTaskGrantId(),
                        execution.getTaskGrantVersion(),execution.getAssignmentRevision(),
                        execution.getTargetAgentId(),execution.getPermittedOperation(),purpose,
                        execution.getExecutionId(),execution.getRunId(),runtimeInstanceId);
            if (admission==null || !same(execution.getTaskGrantId(),admission.grantId())
                    || execution.getTaskGrantVersion()!=admission.grantVersion()
                    || execution.getAssignmentRevision()!=admission.assignmentRevision()
                    || !same(execution.getTargetAgentId(),admission.targetAgentId())
                    || !same(execution.getPermittedOperation(),admission.operation())
                    || !textFile && !skillExecution && !admission.paidExecutionAuthorized())
                throw failure(Reason.GRANT_REVOKED);
            return admission;
        } catch (RuntimeException denied) { throw failure(Reason.GRANT_REVOKED); }
    }

    private static String v3ReadPurpose(PersonalWorkspaceExecutionEntity execution) {
        return execution.getConversationProviderStartedAt()==null ? "INPUTS" : "EXISTING_RUN";
    }

    private static String conversationAuthorityPurpose(PersonalWorkspaceExecutionEntity execution) {
        if (execution.getControlledConsentId()==null) return "NEW_EXECUTION";
        return execution.getConversationProviderStartedAt()==null ? "PROVIDER_START" : "EXISTING_RUN";
    }

    /** Current Chat ACL is independent from consumed cost authority and is checked without a Chat row lock. */
    private void requireCurrentControlledConversationAccess(OwnerScope scope,
            PersonalWorkspaceExecutionEntity execution) {
        if (execution.getControlledConsentId()==null) return;
        if (conversationAccess==null || execution.getConversationId()==null)
            throw failure(Reason.CAPABILITY_UNAVAILABLE);
        try {
            var conversation=conversationAccess.requireAccessible(
                    new WorkspaceConversationAccessService.Scope(
                            scope.tenantId(),scope.clientId(),scope.ownerJiacn()),
                    execution.getConversationId());
            if (conversation==null || !same(execution.getConversationId(),conversation.conversationId())
                    || !same("bounty",conversation.scopeType())
                    || !same(execution.getTaskId(),conversation.taskId())
                    || !same("task:"+execution.getTaskId(),conversation.scopeKey())
                    || conversation.targetAgentIds()==null
                    || !conversation.targetAgentIds().contains(execution.getTargetAgentId()))
                throw failure(Reason.NOT_FOUND);
        } catch (Failure denied) { throw denied; }
        catch (RuntimeException denied) { throw failure(Reason.NOT_FOUND); }
    }

    @Override
    public ExecutionCapabilities nativeLocalFileCapabilities() {
        return conversationExecutionEnabled && executionAvailable && skillExecutions != null
                ? new ExecutionCapabilities(executionMimeTypes.stream().sorted().toList(),SUPPORTED_INPUT_MIME_TYPES.stream().sorted().toList(),true)
                : new ExecutionCapabilities(List.of(),List.of(),false);
    }

    @Override
    @Transactional(readOnly = true, rollbackFor = Exception.class)
    public ExecutionHistoryView list(OwnerScope scope, int limit, Long beforeCreatedAt,
            String beforeExecutionId) {
        validateOwnerScope(scope);
        if (limit < 1 || limit > 100
                || (beforeCreatedAt == null) != (beforeExecutionId == null)
                || (beforeCreatedAt != null && beforeCreatedAt < 0)) {
            throw failure(Reason.BAD_REQUEST);
        }
        if (beforeExecutionId != null) id(beforeExecutionId, "beforeExecutionId", 100);
        List<PersonalWorkspaceExecutionEntity> rows = executions.listHistory(
                scope.tenantId(), scope.clientId(), scope.ownerJiacn(),
                beforeCreatedAt, beforeExecutionId, limit + 1);
        if (rows == null || rows.size() > limit + 1) throw failure(Reason.STORAGE_UNAVAILABLE);
        List<PersonalWorkspaceExecutionEntity> owned = new ArrayList<>(rows.size());
        Set<String> executionIds = new LinkedHashSet<>();
        for (PersonalWorkspaceExecutionEntity row : rows) {
            if (!isExactOwner(scope, row) || !validHistoryRow(row)
                    || !executionIds.add(row.getExecutionId())
                    || !strictlyBeforeCursor(row, beforeCreatedAt, beforeExecutionId)) {
                // Mapper exactness is the primary boundary. Treat any contaminated row as an
                // unavailable page rather than returning a partial page or advancing past it.
                throw failure(Reason.STORAGE_UNAVAILABLE);
            }
            owned.add(row);
        }
        owned.sort(PersonalWorkspaceExecutionServiceImpl::compareHistoryRows);
        boolean more = owned.size() > limit;
        if (more) owned = new ArrayList<>(owned.subList(0, limit));
        List<ExecutionSummary> items = owned.stream().map(row -> new ExecutionSummary(
                row.getExecutionId(), row.getTargetAgentId(), row.getExecutionState(),
                row.getOutputContentMimeType(), row.getCreatedAt())).toList();
        ExecutionCursor next = more
                ? new ExecutionCursor(owned.getLast().getCreatedAt(), owned.getLast().getExecutionId())
                : null;
        return new ExecutionHistoryView(items, next);
    }

    @Override
    @Transactional(readOnly = true, rollbackFor = Exception.class)
    public ExecutionView getByIdempotencyKey(OwnerScope scope, String idempotencyKey) {
        validateOwnerScope(scope); validateIdempotency(idempotencyKey);
        PersonalWorkspaceExecutionEntity execution = executions.findRequestByIdempotency(
                scope.tenantId(), scope.clientId(), scope.ownerJiacn(), idempotencyKey);
        if (execution == null || !isExactOwner(scope, execution)
                || !same(execution.getIdempotencyKey(), idempotencyKey)) {
            throw failure(Reason.NOT_FOUND);
        }
        return requestView(scope, execution);
    }

    @Override
    @Transactional(readOnly = true, rollbackFor = Exception.class)
    public ExecutionView get(OwnerScope scope, String executionId) {
        validateOwnerScope(scope); id(executionId, "executionId", 100);
        PersonalWorkspaceExecutionEntity execution = executions.find(scope.tenantId(), scope.clientId(),
                scope.ownerJiacn(), executionId);
        if (execution == null) throw failure(Reason.NOT_FOUND); return view(scope, execution);
    }

    @Override
    public List<? extends ConversationCommandView> runtimeConversationCommandViews(RuntimeScope scope,int limit) {
        requireConversationExecutionEnabled();validateRuntimeScope(scope);
        if (limit<1 || limit>16) throw failure(Reason.BAD_REQUEST);
        List<ConversationCommandView> result=new ArrayList<>();
        Long afterCreatedAt=null;
        String afterExecutionId=null;
        while (result.size()<limit) {
            var rows=executions.listQueuedConversationsByTarget(scope.tenantId(),scope.clientId(),
                    scope.ownerJiacn(),scope.agentId(),afterCreatedAt,afterExecutionId,16);
            if (rows==null) throw failure(Reason.NOT_FOUND);
            if (rows.isEmpty()) break;
            if (rows.size()>16) throw failure(Reason.TASK_CONFLICT);
            for (var candidate:rows) {
                if (candidate==null || candidate.getCreatedAt()==null || candidate.getCreatedAt()<0
                        || !safeId(candidate.getExecutionId(),100)
                        || (afterCreatedAt!=null && (candidate.getCreatedAt()<afterCreatedAt
                            || (candidate.getCreatedAt().equals(afterCreatedAt)
                                && compareUtf8(candidate.getExecutionId(),afterExecutionId)<=0))))
                    throw failure(Reason.TASK_CONFLICT);
                afterCreatedAt=candidate.getCreatedAt();
                afterExecutionId=candidate.getExecutionId();
            }
            // Advance the keyset on the original FIFO page, not its delivery order.
            for (var candidate:roundRobin(rows,PersonalWorkspaceExecutionEntity::getOwnerJiacn)) {
                if (result.size()>=limit || !Objects.equals(6,candidate.getExecutionProtocolVersion()) || !"CONVERSATION".equals(candidate.getExecutionMode())
                        || candidate.getConversationProviderStartedAt()!=null
                        || !"QUEUED".equals(candidate.getExecutionState())
                        || !same(candidate.getTenantId(),scope.tenantId())
                        || !same(candidate.getClientId(),scope.clientId())
                        || !same(candidate.getTargetAgentId(),scope.agentId())) continue;
                try {
                    // Match claim/input lock order. Never retain one task lock while reading another.
                    final RuntimeScope taskScope=executionScope(scope,candidate.getExecutionId(),candidate.getRunId());
                    java.util.function.Supplier<ConversationCommandView> view=()->withConversationRoot(
                            taskScope,candidate.getExecutionId(),candidate.getRunId(),false,
                            execution -> commandView(taskScope,candidate,execution));
                    result.add(nativeMutation(taskScope,view));
                } catch (Failure stale) {
                    if (stale.getReason()!=Reason.NOT_FOUND && stale.getReason()!=Reason.GRANT_REVOKED
                            && stale.getReason()!=Reason.TASK_CONFLICT) throw stale;
                }
            }
            if (rows.size()<16) break;
        }
        return List.copyOf(result);
    }

    /** Round robin over the visible page, preserving each owner's FIFO and the oldest request. */
    static <T> List<T> roundRobin(List<T> page,java.util.function.Function<T,String> owner) {
        if(page.size()<3)return page;
        var groups=new java.util.LinkedHashMap<String,java.util.ArrayDeque<T>>();
        for(T item:page)groups.computeIfAbsent(owner.apply(item),k->new java.util.ArrayDeque<>()).add(item);
        if(groups.size()==1)return page;
        var ordered=new ArrayList<T>(page.size());
        while(ordered.size()<page.size())for(var group:groups.values())if(!group.isEmpty())ordered.add(group.remove());
        return ordered;
    }

    private ConversationCommandView commandView(RuntimeScope scope,
            PersonalWorkspaceExecutionEntity candidate,PersonalWorkspaceExecutionEntity execution) {
        if (!same(candidate.getExecutionId(),execution.getExecutionId())
                || !Objects.equals(candidate.getTaskId(),execution.getTaskId())
                || !same(candidate.getRunId(),execution.getRunId())
                || !Objects.equals(candidate.getControlledConsentId(),execution.getControlledConsentId()))
            throw failure(Reason.TASK_CONFLICT);
        if(!Objects.equals(6,execution.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
        return skillCommand(scope,execution);
    }

    private List<ControlledImageExecutionSourceV3Entity> verifiedV3SourceRows(
            RuntimeScope scope,PersonalWorkspaceExecutionEntity execution) {
        return verifiedV3SourceRows(new OwnerScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn()),execution);
    }
    private List<ControlledImageExecutionSourceV3Entity> verifiedV3SourceRows(
            OwnerScope scope,PersonalWorkspaceExecutionEntity execution) {
        var rows=followupSources.list(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),
                execution.getExecutionId());
        if(rows==null||rows.size()>16||!Objects.equals(3,execution.getExecutionProtocolVersion())
                ||!Set.of("GENERATE_IMAGE","EDIT_IMAGE").contains(execution.getPermittedOperation())
                ||execution.getRuntimeInputSnapshotDigest()==null
                ||!execution.getRuntimeInputSnapshotDigest().matches("[0-9a-f]{64}"))
            throw failure(Reason.GRANT_REVOKED);
        if("EDIT_IMAGE".equals(execution.getPermittedOperation())&&rows.size()!=1)
            throw failure(Reason.GRANT_REVOKED);
        List<Map<String,Object>> inputs=new ArrayList<>(); int ordinal=0;
        for(var row:rows) {
            ordinal++;
            if(row==null||!same(scope.tenantId(),row.getTenantId())
                    ||!same(scope.clientId(),row.getClientId())||!same(scope.ownerJiacn(),row.getOwnerJiacn())
                    ||!same(execution.getExecutionId(),row.getExecutionId())
                    ||!Objects.equals(ordinal,row.getInputOrdinal())
                    ||!same("input_"+ordinal,row.getInputRef())||row.getCreatedAt()==null||row.getCreatedAt()<1
                    ||row.getByteLength()==null||row.getByteLength()<1
                    ||!Set.of("image/jpeg","image/png").contains(row.getContentMimeType())
                    ||row.getContentSha256()==null||!row.getContentSha256().matches("[0-9a-f]{64}"))
                throw failure(Reason.GRANT_REVOKED);
            Map<String,Object> descriptor=v3SourceDescriptor(row,execution.getPermittedOperation());
            try {
                if(row.getSourceJson()==null||!V3_JSON.readTree(row.getSourceJson())
                        .equals(V3_JSON.valueToTree(descriptor))) throw failure(Reason.GRANT_REVOKED);
            } catch(Failure exact) { throw exact; }
            catch(Exception malformed) { throw failure(Reason.GRANT_REVOKED); }
            Map<String,Object> input=new LinkedHashMap<>();
            input.put("byteLength",Long.toString(row.getByteLength()));
            input.put("contentMimeType",row.getContentMimeType());input.put("inputRef",row.getInputRef());
            input.put("sha256",row.getContentSha256());input.put("source",descriptor);inputs.add(input);
        }
        Map<String,Object> domain=new LinkedHashMap<>();domain.put("conversationId",execution.getConversationId());
        domain.put("executionId",execution.getExecutionId());domain.put("inputs",inputs);
        domain.put("noReferencedMaterials",inputs.isEmpty());domain.put("operation",execution.getPermittedOperation());
        domain.put("runId",execution.getRunId());domain.put("schemaVersion",1);domain.put("taskId",execution.getTaskId());
        if(!same(execution.getRuntimeInputSnapshotDigest(),plainSha(v3Json(domain))))
            throw failure(Reason.GRANT_REVOKED);
        return List.copyOf(rows);
    }
    private static Map<String,Object> v3SourceDescriptor(ControlledImageExecutionSourceV3Entity row,
            String operation) {
        Map<String,Object> value=new LinkedHashMap<>();
        if("TASK_LINKED_WORKSPACE_VERSION".equals(row.getSourceKind())) {
            if(!Set.of("GENERATE_IMAGE","EDIT_IMAGE").contains(operation)||row.getFileId()==null||row.getFileVersion()==null
                    ||row.getFileVersion()<1||!("REFERENCE".equals(row.getPurpose())||"INPUT".equals(row.getPurpose()))
                    ||row.getConversationId()!=null||row.getConversationGeneration()!=null
                    ||row.getAssetId()!=null||row.getAssetRevision()!=null||row.getProducerRequestId()!=null
                    ||row.getProducerRequestRevision()!=null||row.getProducerStepId()!=null
                    ||row.getProducerExecutionId()!=null||row.getProducerRunId()!=null
                    ||row.getProducerOutputId()!=null) throw failure(Reason.GRANT_REVOKED);
            value.put("fileId",row.getFileId());value.put("kind",row.getSourceKind());
            value.put("purpose",row.getPurpose());value.put("version",Integer.toString(row.getFileVersion()));
        } else if("CURRENT_CONVERSATION_ASSET".equals(row.getSourceKind())) {
            if(!Set.of("GENERATE_IMAGE","EDIT_IMAGE").contains(operation)||row.getFileId()!=null||row.getFileVersion()!=null
                    ||row.getPurpose()!=null||row.getConversationId()==null
                    ||row.getConversationGeneration()==null||row.getConversationGeneration()<1
                    ||row.getAssetId()==null||row.getAssetRevision()==null||row.getAssetRevision()<1
                    ||row.getProducerRequestId()==null||row.getProducerRequestRevision()==null
                    ||row.getProducerRequestRevision()<1||row.getProducerStepId()==null
                    ||row.getProducerExecutionId()==null||row.getProducerRunId()==null
                    ||row.getProducerOutputId()==null) throw failure(Reason.GRANT_REVOKED);
            value.put("assetId",row.getAssetId());value.put("assetRevision",Long.toString(row.getAssetRevision()));
            value.put("conversationGeneration",Long.toString(row.getConversationGeneration()));
            value.put("conversationId",row.getConversationId());value.put("kind",row.getSourceKind());
            value.put("producerExecutionId",row.getProducerExecutionId());value.put("producerOutputId",row.getProducerOutputId());
            value.put("producerRequestId",row.getProducerRequestId());value.put("producerRunId",row.getProducerRunId());
            value.put("producerStepId",row.getProducerStepId());
        } else throw failure(Reason.GRANT_REVOKED);
        return value;
    }
    private static String v3Json(Object value) {
        try { return V3_JSON.writeValueAsString(value); }
        catch(Exception impossible) { throw failure(Reason.GRANT_REVOKED); }
    }
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConversationLease claimConversationStart(RuntimeScope authenticatedScope, String executionId, String runId,
            String commandId, String messageId) {
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        requireConversationExecutionEnabled();
        var candidate=runtimeExecution(scope,executionId,runId,false);
        if (!"CONVERSATION".equals(candidate.getExecutionMode())) throw failure(Reason.NOT_FOUND);
        requireStartCommand(candidate,commandId,messageId);
        return withConversationRoot(scope,executionId,runId,true,execution -> {
            requireStartCommand(execution,commandId,messageId);
            if(Objects.equals(6,execution.getExecutionProtocolVersion()))requireCommandCapabilities(scope,execution,skillRow(skillOwner(scope),execution.getExecutionId(),false));
            // A previously admitted Provider call may be complete, in flight or outcome-unknown.
            // Do not reissue it merely because the client or lease changed.
            if (execution.getConversationProviderStartedAt()!=null) throw failure(Reason.TASK_CONFLICT);
            long now=System.currentTimeMillis();
            Long expiry=execution.getConversationLeaseExpiresAt();
            if (expiry!=null && expiry>now) {
                if (!same(scope.runtimeInstanceId(),execution.getConversationLeaseRuntimeId()))
                    throw failure(Reason.TASK_CONFLICT);
                return conversationLease(execution);
            }
            long next;
            try { next=Math.addExact(Objects.requireNonNullElse(execution.getConversationLeaseVersion(),0L),1L); }
            catch (ArithmeticException overflow) { throw failure(Reason.TASK_CONFLICT); }
            if(next>MAX_SAFE_INTEGER)throw failure(Reason.TASK_CONFLICT);
            if(Objects.equals(6,execution.getExecutionProtocolVersion())) {
                var skill=skillRow(skillOwner(scope),execution.getExecutionId(),true);
                if(!"READY".equals(skill.getPhase()))throw failure(Reason.TASK_CONFLICT);
                long version=skill.getVersion();skill.setPhase("RUNNING");skillCas(skill,"READY",version);
            }
            execution.setConversationLeaseVersion(next).setConversationLeaseToken(UUID.randomUUID().toString())
                    .setConversationLeaseRuntimeId(scope.runtimeInstanceId())
                    .setConversationLeaseExpiresAt(Math.addExact(now,CONVERSATION_LEASE_MILLIS));
            executions.update(execution);
            return conversationLease(execution);
        });
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConversationLease renewConversationLease(RuntimeScope authenticatedScope, String executionId, String runId,
            ConversationFence fence) {
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        requireConversationExecutionEnabled();
        return withConversationRoot(scope,executionId,runId,true,execution -> {
            requireConversationFence(scope,execution,fence,false);
            execution.setConversationLeaseExpiresAt(Math.addExact(System.currentTimeMillis(),CONVERSATION_LEASE_MILLIS));
            executions.update(execution);
            return conversationLease(execution);
        });
    }

    @Override
    public StagedOutput stageConversationOutput(RuntimeScope authenticatedScope, String executionId, String runId,
            ConversationFence fence, String outputId, String filename, String mimeType, byte[] content) {
        byte[] immutable = content == null ? null : content.clone();
        if (immutable == null) throw failure(Reason.BAD_REQUEST);
        return stageConversationUpload(authenticatedScope, executionId, runId, fence, outputId, filename, mimeType,
                () -> new java.io.ByteArrayInputStream(immutable), immutable.length, plainSha(immutable),
                execution -> validateOutputUpload(execution, outputId, filename, mimeType, immutable));
    }

    @Override
    public StagedOutput stageConversationOutputStream(RuntimeScope authenticatedScope, String executionId, String runId,
            ConversationFence fence, String outputId, String filename, String mimeType,
            cn.jia.agent.service.PersonalWorkspaceService.UploadSource source, long byteLength, String hash) {
        return stageConversationUpload(authenticatedScope, executionId, runId, fence, outputId, filename, mimeType,
                source, byteLength, hash,
                execution -> validateNativeOutputMetadata(execution, outputId, filename, mimeType, byteLength));
    }

    private StagedOutput stageConversationUpload(RuntimeScope authenticatedScope, String executionId, String runId,
            ConversationFence fence, String outputId, String filename, String mimeType,
            cn.jia.agent.service.PersonalWorkspaceService.UploadSource source, long byteLength, String hash,
            java.util.function.Consumer<PersonalWorkspaceExecutionEntity> validate) {
        final RuntimeScope scope = executionScope(authenticatedScope, executionId, runId);
        requireConversationExecutionEnabled(); nativeAuthentication(scope);
        if (source == null || byteLength < 0 || !sha(hash)) throw failure(Reason.BAD_REQUEST);
        // Validate actual bytes before creating an addressable object, including idempotent retries.
        try (var input = source.open()) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192]; long count = 0;
            for (int n; (n = input.read(buffer)) != -1;) {
                if (n > byteLength - count) throw failure(Reason.BAD_REQUEST);
                count += n; digest.update(buffer, 0, n);
            }
            if (count != byteLength || !same(HexFormat.of().formatHex(digest.digest()), hash))
                throw failure(Reason.BAD_REQUEST);
        } catch (java.io.IOException failure) { throw failure(Reason.STORAGE_UNAVAILABLE); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        // Original root/ACL/consumed START and lease are checked before storage, and again
        // after preparation. No Runtime or business row lock spans filesystem I/O.
        var preparation=nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,false,false,execution -> {
            requireConversationFence(scope,execution,fence,false);
            validate.accept(execution);
            var existing=executions.lockOutput(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),
                    execution.getExecutionId(),outputId);
            if(existing!=null) requireMatchingStagedOutput(execution,existing,
                    new PersonalWorkspaceStorage.StoredObject(existing.getStorageUri(),hash,byteLength,mimeType));
            return new NativeResultPreparation(nativeExecutionBinding(execution),existing==null?null:preparedOutput(existing));
        }));
        PersonalWorkspaceStorage.StoredObject stored;
        if (preparation.existing() != null) stored = preparation.existing().stored();
        else try (var input = source.open()) {
            stored = storage.storeStream(storageScope(scope), input, byteLength, mimeType);
        } catch (java.io.IOException failure) { throw failure(Reason.STORAGE_UNAVAILABLE); }
        requireStoredUpload(stored, hash, byteLength, mimeType);
        var preparedStored = stored;
        return nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,false,false,execution -> {
            requireConversationFence(scope,execution,fence,false);
            requirePreparedExecution(execution,preparation.execution());
            validate.accept(execution);
            var existing=executions.lockOutput(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),
                    execution.getExecutionId(),outputId);
            if(preparation.existing()!=null) requirePreparedOutput(preparation.existing(),existing);
            return persistStagedOutput(scope,execution,outputId,filename,mimeType,existing,preparedStored);
        }));
    }

    /** Immutable business provenance, independent of the current transport's rotatable boot. */
    private record NativeExecutionBinding(String executionId,String taskId,String runId,String conversationId,
            String targetAgentId,String taskGrantId,Long taskGrantVersion,Long assignmentRevision,String consentId,
            Integer protocolVersion,String operation,String operationGrantId,String inputSnapshotDigest,String outputMime,
            String executionMode,String businessScope,Long grantRevision,String requestHash,String instruction,
            String leaseToken,String leaseRuntimeId,Long leaseVersion,Long leaseExpiresAt,
            Long providerStartedAt,Long providerLeaseVersion) {
        @Override public String toString() { return "NativeExecutionBinding[REDACTED]"; }
    }
    private static NativeExecutionBinding nativeExecutionBinding(PersonalWorkspaceExecutionEntity execution) {
        return new NativeExecutionBinding(execution.getExecutionId(),execution.getTaskId(),execution.getRunId(),
                execution.getConversationId(),execution.getTargetAgentId(),execution.getTaskGrantId(),
                execution.getTaskGrantVersion(),execution.getAssignmentRevision(),execution.getControlledConsentId(),
                execution.getExecutionProtocolVersion(),execution.getPermittedOperation(),execution.getOperationGrantId(),
                execution.getRuntimeInputSnapshotDigest(),execution.getOutputContentMimeType(),execution.getExecutionMode(),execution.getBusinessScope(),
                execution.getGrantRevision(),execution.getRequestHash(),execution.getInstruction(),
                execution.getConversationLeaseToken(),execution.getConversationLeaseRuntimeId(),
                execution.getConversationLeaseVersion(),execution.getConversationLeaseExpiresAt(),
                execution.getConversationProviderStartedAt(),execution.getConversationProviderLeaseVersion());
    }
    private record NativeResultPreparation(NativeExecutionBinding execution,PreparedNativeOutput existing) { }
    private record PreparedNativeOutput(String executionId,String outputId,String filename,
            PersonalWorkspaceStorage.StoredObject stored,boolean committed) { }
    private static PreparedNativeOutput preparedOutput(PersonalWorkspaceExecutionOutputEntity output) {
        return new PreparedNativeOutput(output.getExecutionId(),output.getOutputId(),output.getOriginalFilename(),
                new PersonalWorkspaceStorage.StoredObject(output.getStorageUri(),output.getContentHash(),
                        Objects.requireNonNullElse(output.getByteLength(),-1L),output.getContentMimeType()),
                "COMMITTED".equals(output.getOutputState()));
    }
    private static void requirePreparedExecution(PersonalWorkspaceExecutionEntity execution,NativeExecutionBinding binding) {
        if(!binding.equals(nativeExecutionBinding(execution))) throw failure(Reason.TASK_CONFLICT);
    }
    private static void requirePreparedOutput(PreparedNativeOutput prepared,PersonalWorkspaceExecutionOutputEntity output) {
        var stored=prepared.stored();
        if(output==null || !same(prepared.executionId(),output.getExecutionId())
                || !same(prepared.outputId(),output.getOutputId())
                || !Objects.equals(prepared.filename(),output.getOriginalFilename())
                || !same(stored.storageUri(),output.getStorageUri())
                || !same(stored.sha256(),output.getContentHash())
                || !Objects.equals(stored.byteLength(),output.getByteLength())
                || !same(stored.mimeType(),output.getContentMimeType())) throw failure(Reason.OUTPUT_CONFLICT);
    }
    /** Exact immutable snapshot read with no Runtime/root/output row locks held. */


    @Override
    @Transactional(rollbackFor = Exception.class)
    public RuntimeFailure failConversation(RuntimeScope authenticatedScope, String executionId, String runId,
            ConversationFence fence, String code) {
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        requireConversationExecutionEnabled();runtimeFailureCode(code);
        return withConversationRoot(scope,executionId,runId,true,false,true,execution -> {
            requireConversationFence(scope,execution,fence,"FAILED".equals(execution.getExecutionState()));
            var result=failLocked(scope,execution,code);
            return new RuntimeFailure(execution.getExecutionId(),execution.getRunId(),
                    nativeScope(skillMap(skillRow(skillOwner(scope),execution.getExecutionId(),false).getSnapshotJson())),
                    execution.getTargetAgentId(),result.state(),result.failureCode());
        });
    }

    private void requireConversationExecutionEnabled() {
        if (!conversationExecutionEnabled) throw failure(Reason.CAPABILITY_UNAVAILABLE);
    }

    private static ConversationLease conversationLease(PersonalWorkspaceExecutionEntity execution) {
        return new ConversationLease(execution.getExecutionId(),execution.getConversationLeaseVersion(),
                execution.getConversationLeaseToken(),execution.getConversationLeaseExpiresAt());
    }

    private static void requireConversationFence(RuntimeScope scope,PersonalWorkspaceExecutionEntity execution,
            ConversationFence fence, boolean terminalReplay) {
        Long expiry=execution.getConversationLeaseExpiresAt();
        if (fence==null || fence.version()<1 || fence.version()>MAX_SAFE_INTEGER || fence.token()==null || fence.token().isBlank()
                || execution.getConversationLeaseVersion()==null || execution.getConversationLeaseVersion()!=fence.version()
                || !same(fence.token(),execution.getConversationLeaseToken())
                || !same(scope.runtimeInstanceId(),execution.getConversationLeaseRuntimeId())
                || expiry==null || (!terminalReplay && expiry<=System.currentTimeMillis()))
            throw failure(Reason.TASK_CONFLICT);
    }

    private static void requireStartCommand(PersonalWorkspaceExecutionEntity execution,
            String commandId, String messageId) {
        if (!same("pwe_cmd_" + plainSha("command\n" + execution.getExecutionId()), commandId)
                || !same("pwe_msg_" + plainSha("message\n" + execution.getExecutionId()), messageId)) {
            throw failure(Reason.NOT_FOUND);
        }
    }

    private void validateOutputUpload(PersonalWorkspaceExecutionEntity execution,String outputId,
            String originalFilename,String contentMimeType,byte[] content) {
        // Retired execution protocols must not fall through to a format-specific uploader.
        // File bytes are opaque here; the native contract owns metadata/authorization,
        // while storage owns byte length and digest integrity, not Office/image parsing.
        if (!Objects.equals(6, execution.getExecutionProtocolVersion()))
            throw failure(Reason.CAPABILITY_UNAVAILABLE);
        if (content == null) throw failure(Reason.BAD_REQUEST);
        validateNativeOutputMetadata(execution, outputId, originalFilename, contentMimeType, content.length);
    }
    private void validateNativeOutputMetadata(PersonalWorkspaceExecutionEntity execution, String outputId,
            String originalFilename, String contentMimeType, long byteLength) {
        if (!Objects.equals(6, execution.getExecutionProtocolVersion())) throw failure(Reason.CAPABILITY_UNAVAILABLE);
        id(outputId, "outputId", 100); id(originalFilename, "filename", 255);
        if (byteLength < 0 || originalFilename.contains("/") || originalFilename.contains("\\")
                || originalFilename.equals(".") || originalFilename.equals("..")) throw failure(Reason.BAD_REQUEST);
        var spec = skillObject(skillMap(skillRow(new OwnerScope(execution.getTenantId(), execution.getClientId(),
                execution.getOwnerJiacn()), execution.getExecutionId(), false).getSnapshotJson()).get("outputs"));
        if (!((List<?>) spec.get("mimeTypes")).contains(contentMimeType)) throw failure(Reason.BAD_REQUEST);
    }
    private static void requireStoredUpload(PersonalWorkspaceStorage.StoredObject stored,String hash,
            long byteLength,String contentMimeType) {
        if(stored==null||stored.storageUri()==null||stored.storageUri().isBlank()
                ||!same(hash,stored.sha256())||stored.byteLength()!=byteLength
                ||!same(contentMimeType,stored.mimeType())) throw failure(Reason.STORAGE_UNAVAILABLE);
    }
    private static void requireMatchingStagedOutput(PersonalWorkspaceExecutionEntity execution,
            PersonalWorkspaceExecutionOutputEntity previous,PersonalWorkspaceStorage.StoredObject stored) {
        if(!same(previous.getContentHash(),stored.sha256())||!Objects.equals(previous.getByteLength(),stored.byteLength())
                ||!same(previous.getContentMimeType(),stored.mimeType())
                ||!same(filePurpose(previous),"CONVERSATION".equals(execution.getExecutionMode())?"CONVERSATION":"FILE")
                ||!"STAGED".equals(previous.getOutputState())) throw failure(Reason.OUTPUT_CONFLICT);
    }

    /** Row-only stage phase; all native lanes prepare storage before persistent fencing. */
    private StagedOutput persistStagedOutput(RuntimeScope scope,PersonalWorkspaceExecutionEntity execution,
            String outputId,String originalFilename,String contentMimeType,
            PersonalWorkspaceExecutionOutputEntity previous,PersonalWorkspaceStorage.StoredObject stored) {
        if(previous!=null) {
            requireMatchingStagedOutput(execution,previous,stored);
            return new StagedOutput(outputId,previous.getContentHash(),previous.getByteLength(),previous.getOutputState());
        }
        long now = System.currentTimeMillis();
        PersonalWorkspaceExecutionOutputEntity output = new PersonalWorkspaceExecutionOutputEntity()
                .setOutputId(outputId).setExecutionId(execution.getExecutionId()).setOwnerJiacn(scope.ownerJiacn())
                .setOriginalFilename(originalFilename).setContentMimeType(contentMimeType).setByteLength(stored.byteLength())
                .setContentHash(stored.sha256()).setStorageUri(stored.storageUri())
                .setOutputPurpose("CONVERSATION".equals(execution.getExecutionMode()) ? "CONVERSATION" : "FILE")
                .setOutputState("STAGED")
                .setWorkspaceFileId(null).setWorkspaceFileVersion(null).setArtifactId(null).setArtifactVersion(null)
                .setFormalDeliveryId(null).setPublicationState("PENDING").setPublicationRevision(0L)
                .setPublicationFailureCode(null).setStagedAt(now).setCommittedAt(null);
        scoped(output, scope); executions.insertOutput(output);
        return new StagedOutput(outputId, stored.sha256(), stored.byteLength(), "STAGED");
    }

    private static void requireConversationOutputState(PersonalWorkspaceExecutionEntity execution,
            PersonalWorkspaceExecutionOutputEntity output) {
        if (!"CONVERSATION".equals(output.getOutputPurpose()) || output.getWorkspaceFileId()!=null
                || output.getWorkspaceFileVersion()!=null || output.getArtifactId()!=null
                || output.getFormalDeliveryId()!=null || !"PENDING".equals(output.getPublicationState()))
            throw failure(Reason.OUTPUT_CONFLICT);
        if ("COMMITTED".equals(output.getOutputState())) return;
        if (!"STAGED".equals(output.getOutputState()) || !"QUEUED".equals(execution.getExecutionState()))
            throw failure(Reason.OUTPUT_CONFLICT);
    }
    /** Root -> grant admission -> execution/output; no execution-to-task lock inversion. */
    private <T> T withConversationRoot(RuntimeScope scope,String executionId,String runId,boolean lock,
            java.util.function.Function<PersonalWorkspaceExecutionEntity,T> action) {
        return withConversationRoot(scope,executionId,runId,lock,false,false,action);
    }
    private <T> T withConversationRoot(RuntimeScope scope,String executionId,String runId,boolean lock,
            boolean allowCommitted,boolean allowFailed,
            java.util.function.Function<PersonalWorkspaceExecutionEntity,T> action) {
        return withVerifiedRoot(scope,executionId,runId,lock,allowCommitted,allowFailed,(execution,verified)->action.apply(execution));
    }
    // A verified snapshot is scoped to this locked read only, never to an HTTP request or lease.
    private <T> T withVerifiedRoot(RuntimeScope scope,String executionId,String runId,boolean lock,
            boolean allowCommitted,boolean allowFailed,
            java.util.function.BiFunction<PersonalWorkspaceExecutionEntity,VerifiedSkill,T> action) {
        validateRuntimeScope(scope);id(executionId,"executionId",100);id(runId,"runId",100);
        if (conversationAccess==null) throw failure(Reason.CAPABILITY_UNAVAILABLE);
        // This read selects the immutable business root, not an execution grant.
        var candidate=runtimeExecution(scope,executionId,runId,false,allowCommitted,allowFailed);
        var owner=skillOwner(scope);
        java.util.function.Supplier<T> inConversation=()->conversationAccess.withLockedAccessible(
                new WorkspaceConversationAccessService.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn()),
                candidate.getConversationId(),access->{
                    var execution=runtimeExecution(scope,executionId,runId,lock,allowCommitted,allowFailed);
                    if (!Objects.equals(candidate.getBusinessScope(),execution.getBusinessScope())
                            || !Objects.equals(candidate.getConversationId(),execution.getConversationId())
                            || !Objects.equals(candidate.getTaskId(),execution.getTaskId())
                            || !Objects.equals(candidate.getTaskGrantId(),execution.getTaskGrantId())
                            || !Objects.equals(candidate.getTaskGrantVersion(),execution.getTaskGrantVersion())
                            || !Objects.equals(candidate.getAssignmentRevision(),execution.getAssignmentRevision())
                            || !Objects.equals(candidate.getGrantRevision(),execution.getGrantRevision()))
                        throw failure(Reason.TASK_CONFLICT);
                    requireSkillConversationScope(access,execution);
                    var verified=verifiedSkill(owner,executionId,false);
                    var frozenScope=nativeScope(verified.snapshot());
                    if(!Objects.equals(frozenScope.kind(),execution.getBusinessScope())
                            ||!Objects.equals(frozenScope.taskId(),execution.getTaskId())
                            ||!same(frozenScope.conversationId(),execution.getConversationId())
                            ||access.lifecycleGeneration()!=Long.parseLong(frozenScope.conversationGeneration()))
                        throw failure(Reason.GRANT_REVOKED);
                    if("TASK".equals(execution.getBusinessScope()))
                        requireConversationGrant(owner,execution,"NEW_EXECUTION",scope.runtimeInstanceId());
                    else requirePrivateAgent(owner,execution.getTargetAgentId());
                    return action.apply(execution,verified);
                });
        if("PRIVATE".equals(candidate.getBusinessScope()))return inConversation.get();
        if(taskMutations==null||conversationGrants==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
        return taskMutations.executeWithLockedTaskRootInOwnerScope(scope.tenantId(),scope.clientId(),
                scope.ownerJiacn(),candidate.getTaskId(),root->{
                    requireConversationRoot(root,owner,candidate.getTaskId(),candidate.getTargetAgentId(),
                            candidate.getAssignmentRevision());
                    return inConversation.get();
                });
    }

    private static boolean nativeTurnFailure(String code) {
        return "NATIVE_EXECUTION_TURN_FAILED".equals(code)||"NATIVE_EXECUTION_TURN_INTERRUPTED".equals(code);
    }
    private ExecutionView failLocked(RuntimeScope scope,PersonalWorkspaceExecutionEntity execution,String code) {
        if ("FAILED".equals(execution.getExecutionState())) {
            if(Objects.equals(6,execution.getExecutionProtocolVersion())) {
                var recorded=skillRow(skillOwner(scope),execution.getExecutionId(),false).getLastErrorCode();
                if(nativeTurnFailure(recorded)&&!Objects.equals(recorded,code))throw failure(Reason.TASK_CONFLICT);
            }
            return view(new OwnerScope(scope.tenantId(), scope.clientId(), scope.ownerJiacn()), execution);
        }
        if (!"QUEUED".equals(execution.getExecutionState())) throw failure(Reason.NOT_FOUND);
        if(Objects.equals(6,execution.getExecutionProtocolVersion())) {
            var skill=skillRow(skillOwner(scope),execution.getExecutionId(),true);String phase=skill.getPhase();long version=skill.getVersion();
            if(!Set.of("READY","RUNNING","WAITING_PROVIDER","RESULT_UNKNOWN").contains(phase))throw failure(Reason.TASK_CONFLICT);
            boolean uncertain=skillMap(skill.getEffectsJson()).values().stream().map(PersonalWorkspaceExecutionServiceImpl::skillObject).anyMatch(e->!Set.of("SUCCEEDED","FAILED").contains(e.get("status")));
            if(nativeTurnFailure(skill.getLastErrorCode())&&!Objects.equals(skill.getLastErrorCode(),code))throw failure(Reason.TASK_CONFLICT);
            String recorded=nativeTurnFailure(code)?code:(uncertain?"SKILL_EFFECT_RESULT_UNKNOWN":RUNTIME_FAILURE_CODE);
            if(!uncertain||!"RESULT_UNKNOWN".equals(phase)||!Objects.equals(recorded,skill.getLastErrorCode())) {
                skill.setPhase(uncertain?"RESULT_UNKNOWN":"FAILED").setLastErrorCode(recorded);skillCas(skill,phase,version);
            }
            if(uncertain)return view(skillOwner(scope),execution);
        }
        execution.setExecutionState("FAILED").setFailureCode(RUNTIME_FAILURE_CODE)
                .setFailureMessage(RUNTIME_FAILURE_MESSAGE).setFailedAt(System.currentTimeMillis());
        executions.update(execution);
        signalProjectionAfterCommit(execution);
        return view(new OwnerScope(scope.tenantId(), scope.clientId(), scope.ownerJiacn()), execution);
    }

    private cn.jia.agent.service.TaskAssigneeAuthorityService assigneeAuthority;
    @Autowired public void setAssigneeAuthority(cn.jia.agent.service.TaskAssigneeAuthorityService authority) {
        this.assigneeAuthority=Objects.requireNonNull(authority);
    }
    private RuntimeScope executionScope(RuntimeScope authenticated,String executionId,String runId) {
        validateRuntimeScope(authenticated);id(executionId,"executionId",100);id(runId,"runId",100);
        var candidate=executions.findForRuntime(authenticated.tenantId(),authenticated.clientId(),
                authenticated.executorOwnerJiacn(),authenticated.agentId(),executionId,runId);
        requireNativeExecutionScope(candidate);
        if(!same(candidate.getExecutionId(),executionId)||!same(candidate.getRunId(),runId)
                ||!same(candidate.getTenantId(),authenticated.tenantId())||!same(candidate.getClientId(),authenticated.clientId())
                ||!same(candidate.getTargetAgentId(),authenticated.agentId()))throw failure(Reason.NOT_FOUND);
        if("TASK".equals(candidate.getBusinessScope())) {
            final cn.jia.agent.service.TaskAssigneeAuthorityService.Target target;
            try {
                target=assigneeAuthority.requireGrantTarget(candidate.getTenantId(),candidate.getClientId(),
                        candidate.getOwnerJiacn(),candidate.getTaskId(),candidate.getTaskGrantId(),candidate.getTaskGrantVersion());
            } catch (cn.jia.agent.service.AgentTaskExecutionGrantException | AgentServiceImpl.AgentBizException unavailable) {
                throw failure(Reason.NOT_FOUND);
            }
            if(!same(target.ownerJiacn(),authenticated.executorOwnerJiacn())
                    || !same(target.agentId(),authenticated.agentId())) throw failure(Reason.NOT_FOUND);
        } else if(!same(candidate.getOwnerJiacn(),authenticated.executorOwnerJiacn())) throw failure(Reason.NOT_FOUND);
        return new RuntimeScope(authenticated.tenantId(),authenticated.clientId(),candidate.getOwnerJiacn(),
                authenticated.agentId(),authenticated.runtimeInstanceId(),authenticated.executorOwnerJiacn());
    }

    private static void requireNativeExecutionScope(PersonalWorkspaceExecutionEntity execution) {
        if(execution==null||!Objects.equals(6,execution.getExecutionProtocolVersion())
                ||!"CONVERSATION".equals(execution.getExecutionMode())
                ||!safeId(execution.getConversationId(),100)||execution.getGrantRevision()==null||execution.getGrantRevision()<1)
            throw failure(Reason.NOT_FOUND);
        if("PRIVATE".equals(execution.getBusinessScope())) {
            if(execution.getTaskId()!=null||execution.getTaskGrantId()!=null
                    ||execution.getTaskGrantVersion()!=null||execution.getAssignmentRevision()!=null)
                throw failure(Reason.NOT_FOUND);
        } else if("TASK".equals(execution.getBusinessScope())) {
            if(!safeId(execution.getTaskId(),100)||!safeId(execution.getTaskGrantId(),100)
                    ||execution.getTaskGrantVersion()==null||execution.getTaskGrantVersion()<1
                    ||execution.getAssignmentRevision()==null||execution.getAssignmentRevision()<0)
                throw failure(Reason.NOT_FOUND);
        } else throw failure(Reason.NOT_FOUND);
    }

    private PersonalWorkspaceExecutionEntity runtimeExecution(RuntimeScope scope, String executionId, String runId,
            boolean lock) {
        return runtimeExecution(scope, executionId, runId, lock, false);
    }
    private PersonalWorkspaceExecutionEntity runtimeExecution(RuntimeScope scope, String executionId, String runId,
            boolean lock, boolean allowCommitted) {
        return runtimeExecution(scope, executionId, runId, lock, allowCommitted, false);
    }
    private PersonalWorkspaceExecutionEntity runtimeExecution(RuntimeScope scope, String executionId, String runId,
            boolean lock, boolean allowCommitted, boolean allowFailed) {
        validateRuntimeScope(scope); id(executionId, "executionId", 100); id(runId, "runId", 100);
        PersonalWorkspaceExecutionEntity execution = lock
                ? executions.lock(scope.tenantId(), scope.clientId(), scope.ownerJiacn(), executionId)
                : executions.find(scope.tenantId(), scope.clientId(), scope.ownerJiacn(), executionId);
        requireNativeExecutionScope(execution);
        if(!same(executionId,execution.getExecutionId())||!same(runId,execution.getRunId()))throw failure(Reason.NOT_FOUND);
        boolean stateAllowed = "QUEUED".equals(execution.getExecutionState())
                || (allowCommitted && Set.of("OUTPUT_COMMITTED","RESULT_COMMITTED").contains(execution.getExecutionState()))
                || (allowFailed && "FAILED".equals(execution.getExecutionState()));
        if (!same(execution.getTargetAgentId(), scope.agentId()) || !stateAllowed) {
            throw failure(Reason.NOT_FOUND);
        }
        return execution;
    }

    private ExecutionView view(OwnerScope scope, PersonalWorkspaceExecutionEntity execution) {
        return view(scope, execution, runtimeInputs(scope, execution.getExecutionId()));
    }
    private ExecutionView requestView(OwnerScope scope, PersonalWorkspaceExecutionEntity execution) {
        List<PersonalWorkspaceExecutionInputEntity> rows = executions.listInputs(
                scope.tenantId(), scope.clientId(), scope.ownerJiacn(), execution.getExecutionId());
        if (rows == null || rows.stream().anyMatch(row -> !isExactInput(
                scope, execution.getExecutionId(), row))) {
            throw failure(Reason.NOT_FOUND);
        }
        return view(scope, execution, rows.stream().map(PersonalWorkspaceExecutionServiceImpl::runtimeInput)
                .toList());
    }
    private ExecutionView view(OwnerScope scope, PersonalWorkspaceExecutionEntity execution,
            List<RuntimeInput> inputs) {
        String mode = execution.getExecutionMode() == null ? "PRIVATE" : execution.getExecutionMode();
        String workItemState = "TASK".equals(mode) ? taskWorkItemState(scope, execution) : null;
        return new ExecutionView(execution.getExecutionId(), execution.getTaskId(), execution.getRunId(),
                execution.getConversationId(), execution.getTargetAgentId(), execution.getExecutionState(),
                execution.getFailureCode(), execution.getFailureMessage(), execution.getGrantRevision(),
                execution.getOutputContentMimeType(), inputs, null, mode,
                "TASK".equals(mode) ? execution.getTaskId() : null, execution.getWorkItemId(), workItemState,
                !Objects.equals(6,execution.getExecutionProtocolVersion())
                        && Set.of("QUEUED","OUTPUT_STAGED").contains(execution.getExecutionState())
                        ? "UNSUPPORTED_RETIRED_PROTOCOL" : null);
    }
    private List<RuntimeInput> runtimeInputs(OwnerScope scope, String executionId) {
        return executions.listInputs(scope.tenantId(), scope.clientId(), scope.ownerJiacn(), executionId).stream()
                .map(PersonalWorkspaceExecutionServiceImpl::runtimeInput).toList();
    }
    private static RuntimeInput runtimeInput(PersonalWorkspaceExecutionInputEntity input) {
        return new RuntimeInput(input.getInputRef(), input.getFileId(), input.getFileVersion(),
                input.getOriginalFilename(), input.getContentMimeType(), input.getByteLength(),
                input.getContentHash());
    }

    // Historical unit fixtures omit this new NOT NULL database column; the migration defaults it to FILE.
    private static String filePurpose(PersonalWorkspaceExecutionOutputEntity row) {
        return row.getOutputPurpose()==null ? "FILE" : row.getOutputPurpose();
    }


    /**
     * Starts the existing authoritative work-item lease before any execution/file row is locked.
     * The resulting token remains server-side only; the runtime authenticates separately and is
     * revalidated against this persisted snapshot for each content operation.
     */
    private String taskWorkItemState(OwnerScope scope, PersonalWorkspaceExecutionEntity execution) {
        if (workItems == null || execution.getWorkItemId() == null) return "UNAVAILABLE";
        AgentTaskWorkItemEntity item = workItems.findByTaskAndWorkItemId(scope.tenantId(), scope.clientId(),
                scope.ownerJiacn(), execution.getTaskId(), execution.getWorkItemId());
        return item == null ? "UNAVAILABLE" : item.getStatus();
    }


    private static String plainSha(String value) {
        return plainSha(value.getBytes(StandardCharsets.UTF_8));
    }
    private static String plainSha(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String hash(String... values) {
        try { MessageDigest digest=MessageDigest.getInstance("SHA-256"); for (String value:values) { byte[] bytes=Objects.requireNonNullElse(value,"").getBytes(StandardCharsets.UTF_8); digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes); } return HexFormat.of().formatHex(digest.digest()); }
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static boolean isExactOwner(OwnerScope scope, PersonalWorkspaceExecutionEntity execution) {
        return execution != null && same(execution.getTenantId(), scope.tenantId())
                && same(execution.getClientId(), scope.clientId())
                && same(execution.getOwnerJiacn(), scope.ownerJiacn());
    }
    private static boolean isExactInput(OwnerScope scope, String executionId,
            PersonalWorkspaceExecutionInputEntity input) {
        return input != null && same(input.getTenantId(), scope.tenantId())
                && same(input.getClientId(), scope.clientId())
                && same(input.getOwnerJiacn(), scope.ownerJiacn())
                && same(input.getExecutionId(), executionId);
    }
    private static boolean validHistoryRow(PersonalWorkspaceExecutionEntity row) {
        return safeId(row.getExecutionId(), 100) && safeId(row.getTargetAgentId(), 100)
                && safeId(row.getExecutionState(), 40)
                && (resultProtocol(row) && row.getOutputContentMimeType()==null || safeId(row.getOutputContentMimeType(), 127))
                && row.getCreatedAt() != null && row.getCreatedAt() >= 0;
    }
    private static boolean strictlyBeforeCursor(PersonalWorkspaceExecutionEntity row,
            Long beforeCreatedAt, String beforeExecutionId) {
        if (beforeCreatedAt == null) return true;
        return row.getCreatedAt() < beforeCreatedAt
                || (row.getCreatedAt().equals(beforeCreatedAt)
                    && compareUtf8(row.getExecutionId(), beforeExecutionId) < 0);
    }
    private static int compareHistoryRows(PersonalWorkspaceExecutionEntity left,
            PersonalWorkspaceExecutionEntity right) {
        int created = Long.compare(right.getCreatedAt(), left.getCreatedAt());
        return created != 0 ? created : compareUtf8(right.getExecutionId(), left.getExecutionId());
    }
    private static int compareUtf8(String left, String right) {
        byte[] leftBytes = left.getBytes(StandardCharsets.UTF_8);
        byte[] rightBytes = right.getBytes(StandardCharsets.UTF_8);
        int length = Math.min(leftBytes.length, rightBytes.length);
        for (int index = 0; index < length; index++) {
            int compared = Integer.compare(Byte.toUnsignedInt(leftBytes[index]),
                    Byte.toUnsignedInt(rightBytes[index]));
            if (compared != 0) return compared;
        }
        return Integer.compare(leftBytes.length, rightBytes.length);
    }
    private static boolean safeId(String value, int max) {
        return value != null && !value.isBlank() && value.equals(value.strip())
                && value.codePointCount(0, value.length()) <= max
                && value.chars().noneMatch(Character::isISOControl);
    }
    private static boolean same(String left, String right) { return left != null && right != null && MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8)); }
    private static boolean sha(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    private static String identifier(String prefix) { return prefix + UUID.randomUUID().toString().replace("-", ""); }
    private static String family(String mime) { if(mime.startsWith("image/"))return "IMAGE"; if(Set.of("text/plain","text/markdown","text/html","application/json").contains(mime))return "TEXT"; if("application/pdf".equals(mime))return "PDF"; if(mime.contains("spreadsheet"))return "SPREADSHEET"; if(mime.contains("presentation"))return "PRESENTATION"; return "DOCUMENT"; }

    private void validMime(String mime) {
        if (!executionMimeTypes.contains(mime)) throw failure(Reason.BAD_REQUEST);
    }
    private static void runtimeFailureCode(String code) {
        // The code is diagnostic only: the persisted public state and message are fixed server values.
        // Keep accepting stable native failure identifiers so every no-delivery path can terminate the queue.
        if (code == null || !code.matches("[A-Z][A-Z0-9_]{2,63}")) throw failure(Reason.BAD_REQUEST);
    }
    private static Set<String> allowedMimeTypes(PersonalWorkspaceExecutionProperties properties) {
        if (properties == null || properties.allowedMimeTypes() == null || properties.allowedMimeTypes().isEmpty()) {
            throw new IllegalStateException("Personal workspace execution MIME configuration is unavailable");
        }
        LinkedHashSet<String> allowed = new LinkedHashSet<>();
        for (String mime : properties.allowedMimeTypes()) {
            if (!SUPPORTED_OUTPUT_MIME_TYPES.contains(mime) || !allowed.add(mime)) {
                throw new IllegalStateException("Personal workspace execution MIME configuration is invalid");
            }
        }
        return Set.copyOf(allowed);
    }
    private static void validateOwnerScope(OwnerScope scope) { if(scope==null)throw failure(Reason.BAD_REQUEST); id(scope.tenantId(),"tenantId",50); id(scope.clientId(),"clientId",50);id(scope.ownerJiacn(),"owner",50);if("0".equals(scope.ownerJiacn()))throw failure(Reason.BAD_REQUEST); }
    private static void validateRuntimeScope(RuntimeScope scope) { if(scope==null)throw failure(Reason.NOT_FOUND); id(scope.tenantId(),"tenantId",50); id(scope.clientId(),"clientId",50);id(scope.ownerJiacn(),"owner",50);id(scope.executorOwnerJiacn(),"executorOwner",50);id(scope.agentId(),"agentId",100);id(scope.runtimeInstanceId(),"runtimeInstanceId",100);if("0".equals(scope.ownerJiacn()))throw failure(Reason.NOT_FOUND); }
    private static void validateIdempotency(String key) { id(key,"Idempotency-Key",100); }
    private static void id(String value,String name,int max) { if(value==null||value.isBlank()||!value.equals(value.strip())||value.codePointCount(0,value.length())>max||value.chars().anyMatch(Character::isISOControl))throw failure(Reason.BAD_REQUEST); }
    private static String optional(String value,int max) { if(value==null)return null;id(value,"optional",max);return value; }
    private static void instructionText(String value,int max) {
        if(value==null||value.isBlank()||value.codePointCount(0,value.length())>max
                ||value.codePoints().anyMatch(codePoint -> codePoint!='\n'
                        && Character.isISOControl(codePoint)))throw failure(Reason.BAD_REQUEST);
    }
    private static void text(String value,String name,int max) { if(value==null||value.isBlank()||value.codePointCount(0,value.length())>max||value.chars().anyMatch(Character::isISOControl))throw failure(Reason.BAD_REQUEST); }
    private static PersonalWorkspaceStorage.Scope storageScope(OwnerScope scope) { return new PersonalWorkspaceStorage.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn()); }
    private static PersonalWorkspaceStorage.Scope storageScope(RuntimeScope scope) { return new PersonalWorkspaceStorage.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn()); }

    private static void scoped(cn.jia.core.entity.BaseEntity entity,OwnerScope scope){entity.setTenantId(scope.tenantId());entity.setClientId(scope.clientId());}
    private static void scoped(cn.jia.core.entity.BaseEntity entity,RuntimeScope scope){entity.setTenantId(scope.tenantId());entity.setClientId(scope.clientId());}
    private static Failure failure(Reason reason){return new Failure(reason);}
    private cn.jia.agent.skill.SkillManagementService skillManagement;
    @Autowired(required=false)
    public void setSkillManagement(cn.jia.agent.skill.SkillManagementService management) {skillManagement=management;}
    private cn.jia.agent.dao.SkillExecutionDao skillExecutions;
    private cn.jia.agent.service.InstalledSkillDescriptorLookup installedSkills;
    private cn.jia.agent.service.SkillCapabilityLookup skillCapabilities;
    private cn.jia.agent.service.NativeSkillScriptSessionLookup nativeSkillScriptSessions;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setNativeSkillScriptSessions(cn.jia.agent.service.NativeSkillScriptSessionLookup value) {nativeSkillScriptSessions=value;}

    private cn.jia.agent.service.TaskSkillPolicyService skillPolicy;
    private cn.jia.agent.service.SkillSourceAccessService skillSourceAccess;
    private final cn.jia.agent.skill.SkillManifestCodec skillCodec=new cn.jia.agent.skill.SkillManifestCodec();
    @Autowired(required=false)
    public void setSkillExecutionDependencies(cn.jia.agent.dao.SkillExecutionDao executions,
            cn.jia.agent.service.InstalledSkillDescriptorLookup installed,
            cn.jia.agent.service.SkillCapabilityLookup capabilities,cn.jia.agent.service.TaskSkillPolicyService policy) {
        skillExecutions=executions;installedSkills=installed;skillCapabilities=capabilities;skillPolicy=policy;
    }
    @Autowired(required=false)
    public void setSkillSourceAccess(cn.jia.agent.service.SkillSourceAccessService sources) {skillSourceAccess=sources;}
    private void requireSkillEnabled() {
        requireConversationExecutionEnabled();
        if(skillExecutions==null)
            throw failure(Reason.CAPABILITY_UNAVAILABLE);
    }
    private static String skillJson(Object value) {
        try {return cn.jia.agent.service.SkillCanonicalJson.write(value);}
        catch(IllegalArgumentException invalid){throw failure(Reason.BAD_REQUEST);}
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> skillObject(Object value) {
        if(!(value instanceof Map<?,?>))throw failure(Reason.BAD_REQUEST);
        return (Map<String,Object>)value;
    }
    @SuppressWarnings("unchecked") private static List<Map<String,Object>> skillInputs(Map<String,Object> snapshot) {
        if(!(snapshot.get("inputs") instanceof List<?> values))throw failure(Reason.BAD_REQUEST);
        var result=new ArrayList<Map<String,Object>>();for(var input:values)result.add(skillObject(input));return List.copyOf(result);
    }
    private static String skillString(Map<String,Object> value,String key) {
        if(!(value.get(key) instanceof String text)||text.isBlank())throw failure(Reason.BAD_REQUEST);return text;
    }
    private static long skillLong(Object value) {
        if(value==null)throw failure(Reason.BAD_REQUEST);
        try {
            String text=value.toString();if(!text.matches("0|[1-9][0-9]*"))throw failure(Reason.BAD_REQUEST);
            long number=Long.parseLong(text);if(number>MAX_SAFE_INTEGER)throw failure(Reason.BAD_REQUEST);return number;
        }catch(NumberFormatException invalid){throw failure(Reason.BAD_REQUEST);}
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> skillMap(String json) {
        try {return V3_JSON.readValue(json,Map.class);}
        catch(tools.jackson.core.JacksonException | IllegalArgumentException invalid){throw failure(Reason.TASK_CONFLICT);}
    }
    private cn.jia.agent.entity.SkillExecutionEntity skillRow(OwnerScope scope,String executionId,boolean lock) {
        return verifiedSkill(scope,executionId,lock).row();
    }
    private record VerifiedSkill(cn.jia.agent.entity.SkillExecutionEntity row,Map<String,Object> snapshot) {}
    private VerifiedSkill verifiedSkill(OwnerScope scope,String executionId,boolean lock) {
        if(skillExecutions==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
        var row=lock?skillExecutions.lock(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),executionId)
                :skillExecutions.find(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),executionId);
        if(row==null||!same(row.getTenantId(),scope.tenantId())||!same(row.getClientId(),scope.clientId())
                ||!same(row.getOwnerJiacn(),scope.ownerJiacn())||!same(row.getExecutionId(),executionId))throw failure(Reason.TASK_CONFLICT);
        var snapshot=skillMap(row.getSnapshotJson());
        if(!same(plainSha(skillJson(snapshot)),row.getSnapshotSha256()))throw failure(Reason.TASK_CONFLICT);
        return new VerifiedSkill(row,snapshot);
    }
    private static OwnerScope skillOwner(RuntimeScope scope) {return new OwnerScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn());}
    private void skillCas(cn.jia.agent.entity.SkillExecutionEntity row,String expectedPhase,long version) {
        row.setUpdatedAt(System.currentTimeMillis());
        if(!skillExecutions.compareAndSet(row,version,expectedPhase))throw failure(Reason.TASK_CONFLICT);
        row.setVersion(Math.addExact(version,1));
    }
    private static boolean resultProtocol(PersonalWorkspaceExecutionEntity row) {
        return Objects.equals(4,row.getExecutionProtocolVersion()) || Objects.equals(5,row.getExecutionProtocolVersion()) || Objects.equals(6,row.getExecutionProtocolVersion());
    }
    private static cn.jia.agent.service.SkillExecutionService.ScopeView nativeScope(Map<String,Object> snapshot) {
        var scope=skillObject(snapshot.get("scope"));
        if(scope.size()!=4||!scope.keySet().containsAll(Set.of("kind","conversationId","conversationGeneration","taskId")))throw failure(Reason.BAD_REQUEST);
        String kind=skillString(scope,"kind"),conversation=skillString(scope,"conversationId"),generation=skillString(scope,"conversationGeneration");
        id(conversation,"conversationId",100);
        try {if(!generation.matches("[1-9][0-9]{0,18}")||Long.parseLong(generation)<1)throw failure(Reason.BAD_REQUEST);}
        catch(NumberFormatException invalid){throw failure(Reason.BAD_REQUEST);}
        String task=null;
        if("TASK".equals(kind)){task=skillString(scope,"taskId");id(task,"taskId",100);}
        else if(!"PRIVATE".equals(kind)||scope.get("taskId")!=null)throw failure(Reason.BAD_REQUEST);
        return new cn.jia.agent.service.SkillExecutionService.ScopeView(kind,conversation,generation,task);
    }
    private static long nativeGeneration(Map<String,Object> snapshot) {return Long.parseLong(nativeScope(snapshot).conversationGeneration());}
    private static List<Map<String,Object>> nativeSelections(Map<String,Object> snapshot) {
        if (!Integer.valueOf(6).equals(snapshot.get("executionProtocolVersion"))
                || !(snapshot.get("skills") instanceof List<?> values) || snapshot.containsKey("skill")
                || snapshot.containsKey("taskSkillBinding")) throw failure(Reason.BAD_REQUEST);
        var policy=snapshot.get("toolPolicyRef");
        if(!cn.jia.agent.service.SkillExecutionService.NATIVE_LOCAL_FILES_POLICY.equals(policy)
                && !( !values.isEmpty() && (cn.jia.agent.service.SkillExecutionService.NATIVE_SKILL_SCRIPT_POLICY.equals(policy) || NATIVE_DOMAIN_API_POLICY.equals(policy))))throw failure(Reason.BAD_REQUEST);
        var selected=new ArrayList<Map<String,Object>>();var ids=new LinkedHashSet<String>();
        for(var value:values) {
            var item=skillObject(value);var skill=skillObject(item.get("skill"));
            if(!ids.add(skillString(skill,"installationId")))throw failure(Reason.BAD_REQUEST);
            selected.add(item);
        }
        if(snapshot.containsKey("privateDraftLimit")) {
            if(!"PRIVATE".equals(nativeScope(snapshot).kind()) || !NATIVE_DOMAIN_API_POLICY.equals(policy)
                    || selected.size()!=1 || Boolean.FALSE.equals(selected.getFirst().get("domainApi"))
                    || !"tool-maker".equals(skillObject(selected.getFirst().get("skill")).get("key")))
                throw failure(Reason.BAD_REQUEST);
            try { DraftLimit.fromSnapshot(snapshot); }
            catch(IllegalArgumentException invalid){throw failure(Reason.BAD_REQUEST);}
        }
        return List.copyOf(selected);
    }
    private cn.jia.agent.service.AgentManagedSessionLookup.SessionFence verifiedNativeSkills(OwnerScope scope,String agent,Map<String,Object> snapshot,boolean runtimeRequired) {
        var selections=nativeSelections(snapshot);
        if(selections.isEmpty())return null;
        if(installedSkills==null||skillPolicy==null||skillCapabilities==null||skillManagement==null)
            throw failure(Reason.CAPABILITY_UNAVAILABLE);
        var executor=assigneeAuthority.resolveForAssignment(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),agent);
        var runtimeScope=new cn.jia.agent.service.SkillCapabilityLookup.Scope(scope.tenantId(),scope.clientId(),executor.ownerJiacn(),agent);
        var descriptors=installedSkills.read(runtimeScope);
        cn.jia.agent.service.AgentManagedSessionLookup.SessionFence liveFence=null;
        if(runtimeRequired) {
            var context=nativeScope(snapshot);
            if("TASK".equals(context.kind())) {
                var policy=skillPolicy.read(new cn.jia.agent.service.SkillCapabilityLookup.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),agent),context.taskId());
                if(policy==null||policy.decision()!=cn.jia.agent.service.TaskSkillPolicyService.Decision.ALLOWED
                        ||!runtimeScope.equals(policy.runtimeScope()))throw failure(Reason.CAPABILITY_UNAVAILABLE);
                liveFence=policy.fence();
            } else {
                if(runtimeAuthentication==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
                var proof=runtimeAuthentication.currentRegisteredProof(scope.tenantId(),scope.clientId(),agent);
                if(proof==null||!same(proof.scope().ownerJiacn(),scope.ownerJiacn())
                        ||!same(proof.scope().agentId(),agent)||!same(proof.scope().tenantId(),scope.tenantId())
                        ||!same(proof.scope().clientId(),scope.clientId()))throw failure(Reason.CAPABILITY_UNAVAILABLE);
                liveFence=new cn.jia.agent.service.AgentManagedSessionLookup.SessionFence(proof.installationId(),proof.hostId(),proof.scope().runtimeInstanceId(),proof.sessionGeneration());
            }
        }
        var catalog=runtimeRequired?skillCapabilities.lookup(runtimeScope,liveFence):null;
        if(runtimeRequired&&(catalog==null||catalog.state()!=cn.jia.agent.service.SkillCapabilityLookup.State.AVAILABLE))throw failure(Reason.CAPABILITY_UNAVAILABLE);
        // Keep duplicate rejection while avoiding an entire catalog scan per selected installation.
        record Installed(String key,String version,String installation) {}
        var descriptions=descriptors.skills().stream().collect(java.util.stream.Collectors.groupingBy(d->
                new Installed(d.skillKey(),d.skillVersion(),d.installationId())));
        var runtimeFacts=runtimeRequired ? catalog.catalog().skills().stream().collect(java.util.stream.Collectors.groupingBy(d->
                new Installed(d.skillKey(),d.skillVersion(),d.skillInstallationId()))) : null;
        for(var item:selections) {
            var selected=skillObject(item.get("skill"));String key=skillString(selected,"key"), version=skillString(selected,"version");
            var id=new Installed(key,version,skillString(selected,"installationId"));
            var matches=descriptions.get(id);
            if(matches==null||matches.size()!=1)throw failure(Reason.CAPABILITY_UNAVAILABLE);var descriptor=matches.getFirst();
            if(!descriptor.verifiedNative()||!same(descriptor.packageSha256(),skillString(selected,"packageSha256"))
                    ||!selected.containsKey("manifestSha256")||!Objects.equals(descriptor.manifestSha256(),selected.get("manifestSha256")))throw failure(Reason.CAPABILITY_UNAVAILABLE);
            if(NATIVE_DOMAIN_API_POLICY.equals(snapshot.get("toolPolicyRef"))){
                boolean localOnly=Boolean.FALSE.equals(item.get("domainApi"));
                if(localOnly && (selections.size()<2 || !"PRIVATE".equals(nativeScope(snapshot).kind()) || descriptor.manifestJson()!=null) || !localOnly && !descriptor.domainApi())throw failure(Reason.CAPABILITY_UNAVAILABLE);
            }
            boolean instructionPackage=descriptor.manifestJson()==null;
            var manifest=instructionPackage?null:skillMap(descriptor.manifestJson());
            if(!instructionPackage) {
            skillCodec.validateParameters(skillCodec.parseJson(skillJson(manifest.get("parametersSchema")).getBytes(StandardCharsets.UTF_8)),skillJson(snapshot.get("parameters")).getBytes(StandardCharsets.UTF_8));
            var inputs=skillInputs(snapshot);var inputSpec=skillObject(manifest.get("inputs"));
            if(inputs.size()<skillLong(inputSpec.get("minItems"))||inputs.size()>skillLong(inputSpec.get("maxItems")))throw failure(Reason.BAD_REQUEST);
            for(var input:inputs)if(!((List<?>)inputSpec.get("acceptedMimeTypes")).contains(skillString(input,"contentMimeType")))throw failure(Reason.BAD_REQUEST);
            // This bounded multi-skill lane requires a common declared output contract. No
            // inferred union of incompatible manifests or silent removal of their requirements.
            if(!same(skillJson(snapshot.get("outputs")),skillJson(manifest.get("outputs"))))throw failure(Reason.BAD_REQUEST);
            }
            if(runtimeRequired) {
                if(!same(descriptor.runtimeInstallationId(),liveFence.runtimeInstallationId())||!same(descriptor.runtimeHostId(),liveFence.hostId()))throw failure(Reason.CAPABILITY_UNAVAILABLE);
                var facts=runtimeFacts.get(id);
                if(facts==null||facts.size()!=1)throw failure(Reason.CAPABILITY_UNAVAILABLE);var fact=facts.getFirst();
                if(!same(fact.packageSha256(),descriptor.packageSha256())||!Objects.equals(fact.manifestSha256(),descriptor.manifestSha256())
                        ||!fact.enabled()||!Objects.equals(fact.kind(),instructionPackage?"INSTRUCTION":"EXECUTABLE")
                        ||!instructionPackage&&(fact.readiness()!=cn.jia.agent.service.SkillCapabilityLookup.Readiness.READY||fact.toolchainDigest()==null))throw failure(Reason.CAPABILITY_UNAVAILABLE);
                if(instructionPackage) { if(item.get("providerBinding")!=null)throw failure(Reason.BAD_REQUEST); continue; }
                var requirement=skillObject(manifest.get("requirements"));
                if(requirement.get("providerAlias")!=null) {
                    var binding=skillObject(item.get("providerBinding"));
                    if(!same(skillString(requirement,"providerAlias"),skillString(binding,"alias"))||!same(fact.bindingRevision(),skillString(binding,"revision")))throw failure(Reason.CAPABILITY_UNAVAILABLE);
                }else if(item.get("providerBinding")!=null)throw failure(Reason.BAD_REQUEST);
            }
        }
        if(runtimeRequired&&!catalog.sameExecutionFacts(skillCapabilities.lookup(runtimeScope,liveFence)))throw failure(Reason.CAPABILITY_UNAVAILABLE);
        return liveFence;
    }
    private void validateNativeOutputs(Map<String,Object> snapshot) {
        var spec=skillObject(snapshot.get("outputs"));
        if(!(spec.get("mimeTypes") instanceof List<?> types)||!(spec.get("multiple") instanceof Boolean)
                ||!(spec.get("artifactsRequired") instanceof Boolean)||types.stream().anyMatch(t->!(t instanceof String text)||text.isBlank()))throw failure(Reason.BAD_REQUEST);
        if(Boolean.TRUE.equals(spec.get("artifactsRequired"))&&types.isEmpty())throw failure(Reason.BAD_REQUEST);
    }
    private PersonalWorkspaceVersionEntity verifySkillInput(OwnerScope scope,PersonalWorkspaceExecutionEntity execution,Map<String,Object> input,Map<String,Object> snapshot) {
        if(!sha(skillString(input,"sha256"))||skillLong(input.get("byteLength"))<0)throw failure(Reason.BAD_REQUEST);
        var identity=skillObject(input.get("sourceIdentity"));String kind=skillString(input,"sourceKind");
        boolean privateScope="PRIVATE".equals(execution.getBusinessScope());
        if("TASK_LINKED_WORKSPACE_VERSION".equals(kind)||"WORKSPACE_VERSION".equals(kind)) {
            if(privateScope!="WORKSPACE_VERSION".equals(kind))throw failure(Reason.BAD_REQUEST);
            String fileId=skillString(identity,"fileId");long revision=skillLong(identity.get("version"));
            if(revision<1||revision>Integer.MAX_VALUE)throw failure(Reason.BAD_REQUEST);
            if(!privateScope) {
                String purpose=skillString(identity,"purpose");if(!Set.of("INPUT","REFERENCE").contains(purpose))throw failure(Reason.BAD_REQUEST);
                var link=taskLinks.lockBySelection(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),execution.getTaskId(),fileId,(int)revision,purpose);
                if(link==null||!"ACTIVE".equals(link.getLinkState()))throw failure(Reason.GRANT_REVOKED);
            }
            var file=workspace.findFile(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),fileId);
            var version=workspace.findVersion(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),fileId,(int)revision);
            if(file==null||!"ACTIVE".equals(file.getState())||version==null
                    ||!same(version.getContentHash(),skillString(input,"sha256"))||!Objects.equals(version.getByteLength(),skillLong(input.get("byteLength")))
                    ||!same(version.getContentMimeType(),skillString(input,"contentMimeType")))throw failure(Reason.GRANT_REVOKED);
            return version;
        }else if(Set.of("CURRENT_CONVERSATION_ASSET","EXECUTION_RESULT","FORMAL_ARTIFACT").contains(kind)) {
            if(privateScope&&!"CURRENT_CONVERSATION_ASSET".equals(kind))throw failure(Reason.BAD_REQUEST);
            if(skillSourceAccess==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
            skillSourceAccess.requireAuthorized(scope,execution.getTaskId(),execution.getConversationId(),nativeGeneration(snapshot),input);
            return null;
        }else throw failure(Reason.BAD_REQUEST);
    }
    @Override
    public cn.jia.agent.service.SkillExecutionService.Creation create(OwnerScope scope,cn.jia.agent.service.SkillExecutionService.Create command) {
        requireSkillEnabled();validateOwnerScope(scope);if(command==null)throw failure(Reason.BAD_REQUEST);
        if(command.scope()==null||conversationAccess==null)throw failure(Reason.BAD_REQUEST);
        var task=command.scope() instanceof cn.jia.agent.service.SkillExecutionService.TaskScope value?value:null;
        var expectedScope=command.scope().wire();
        id(command.actionEventId(),"actionEventId",100);id(command.scope().conversationId(),"conversationId",100);
        id(command.targetAgentId(),"targetAgentId",100);
        if(command.scope().conversationGeneration()<1)throw failure(Reason.BAD_REQUEST);
        if(task!=null) {
            id(task.taskId(),"taskId",100);id(task.taskGrantId(),"taskGrantId",100);
            if(task.taskGrantVersion()<1||task.assignmentRevision()<0)throw failure(Reason.BAD_REQUEST);
        }
        // Detach caller-owned mutable structures. Body/snapshot values cannot be changed after hashing.
        var snapshot=skillMap(skillJson(command.snapshot()));
        if(!expectedScope.equals(nativeScope(snapshot))||!command.targetAgentId().equals(snapshot.get("targetAgentId"))
                ||!command.actionEventId().equals(snapshot.get("actionEventId"))||skillLong(snapshot.get("schemaVersion"))!=1)throw failure(Reason.BAD_REQUEST);
        if(task!=null) {
            var taskGrant=skillObject(snapshot.get("taskGrant"));
            if(!task.taskGrantId().equals(taskGrant.get("id"))||task.taskGrantVersion()!=skillLong(taskGrant.get("version"))
                    ||task.assignmentRevision()!=skillLong(taskGrant.get("assignmentRevision")))throw failure(Reason.BAD_REQUEST);
        } else if(snapshot.containsKey("taskGrant"))throw failure(Reason.BAD_REQUEST);
        var selections=nativeSelections(snapshot);validateNativeOutputs(snapshot);skillObject(snapshot.get("parameters"));
        boolean direct=snapshot.containsKey("fixedCapability"), offline=snapshot.containsKey("fixedProgram");
        if((direct && offline) || ((direct || offline) && task==null))throw failure(Reason.BAD_REQUEST);
        var fixed=direct || offline ? skillObject(snapshot.get(direct?"fixedCapability":"fixedProgram")):null;
        if(fixed!=null && !(direct?"capability":"program").equals(fixed.get("mode")))throw failure(Reason.BAD_REQUEST);
        if(direct && skillInputs(snapshot).size()!=("file".equals(fixed.get("input"))?1:0))throw failure(Reason.BAD_REQUEST);
        // No audited Provider policy resolver exists for this bounded native lane yet.
        if(selections.stream().anyMatch(i->i.get("providerBinding")!=null))throw failure(Reason.CAPABILITY_UNAVAILABLE);
        String instruction=skillString(snapshot,"instruction");instructionText(instruction,8000);
        var inputs=skillInputs(snapshot);var unique=new LinkedHashSet<String>();
        for(var input:inputs)if(!unique.add(skillString(input,"inputRef")))throw failure(Reason.BAD_REQUEST);
        String sourceDigest=plainSha(skillJson(inputs));
        if(!sourceDigest.equals(snapshot.get("sourceSnapshotDigest")))throw failure(Reason.BAD_REQUEST);
        String digest=plainSha(skillJson(snapshot));String seed=skillJson(List.of(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),command.actionEventId()));
        String executionId="pwe_"+plainSha(seed+"\\nexecution").substring(0,60);String runId="pwe_run_"+plainSha(seed+"\\nrun");String key="skill_"+plainSha(seed);
        java.util.function.BiFunction<AgentTaskMetaEntity,WorkspaceConversationAccessService.ConversationView,cn.jia.agent.service.SkillExecutionService.Creation> admit=(lockedTask,access)->{
            var limit=DraftLimit.fromSnapshot(snapshot);
            if(task==null && (access==null || !same(access.scopeKey(),limit==null ? "agent:"+command.targetAgentId()
                    : WorkspaceConversationAccessService.draftKey(limit.code()))))throw failure(Reason.NOT_FOUND);
            var prior=executions.findByIdempotency(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),key);
            if(prior!=null) {
                if(!Objects.equals(6,prior.getExecutionProtocolVersion())||!same(prior.getRequestHash(),digest)||!same(prior.getExecutionId(),executionId))throw failure(Reason.IDEMPOTENCY_CONFLICT);
                var frozen=skillRow(scope,executionId,false);if(!same(frozen.getSnapshotSha256(),digest))throw failure(Reason.IDEMPOTENCY_CONFLICT);
                requireSkillConversationScope(access,prior);return skillCreation(prior,frozen);
            }
            // A replay above reads an existing member; only a new registration is fenced.
            if(lockedTask!=null && "completed".equals(lockedTask.getRewardStatus())) throw failure(Reason.GRANT_REVOKED);
            var grantTarget=task==null?null:assigneeAuthority.requireGrantTarget(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),
                    task.taskId(),task.taskGrantId(),task.taskGrantVersion());
            if(task==null)requirePrivateAgent(scope,command.targetAgentId());
            var row=new PersonalWorkspaceExecutionEntity().setExecutionId(executionId).setOwnerJiacn(scope.ownerJiacn()).setTaskId(expectedScope.taskId()).setRunId(runId)
                .setExecutionMode("CONVERSATION").setBusinessScope(expectedScope.kind()).setConversationId(expectedScope.conversationId()).setTargetAgentId(command.targetAgentId()).setInstruction(instruction)
                .setOutputContentMimeType(null).setExecutionState("QUEUED").setExecutionProtocolVersion(6).setGrantRevision(1L)
                .setTaskGrantId(task==null?null:task.taskGrantId()).setTaskGrantVersion(task==null?null:task.taskGrantVersion()).setAssignmentRevision(task==null?null:task.assignmentRevision())
                .setPermittedOperation("EXECUTE_SKILL").setControlledConsentId(null).setOperationGrantId(null).setRuntimeInputSnapshotDigest(sourceDigest)
                .setIdempotencyKey(key).setRequestHash(digest).setCreatedAt(System.currentTimeMillis());scoped(row,scope);
            if(requireSkillConversationScope(access,row).lifecycleGeneration()!=command.scope().conversationGeneration())throw failure(Reason.GRANT_REVOKED);
            if(task!=null)requireConversationGrant(scope,row,"NEW_EXECUTION",null);
            var skillFence=verifiedNativeSkills(scope,command.targetAgentId(),snapshot,true);
            long now=System.currentTimeMillis();var bindings=new ArrayList<cn.jia.agent.service.SkillExecutionService.AuthorizedSkill>();
            for(var item:selections) {
                var selected=skillObject(item.get("skill"));
                var binding=skillManagement.executionBinding(scope.tenantId(),scope.clientId(),executionId,plainSha(skillJson(expectedScope.asMap())),row.getGrantRevision(),command.targetAgentId(),skillString(selected,"installationId"));
                bindings.add(new cn.jia.agent.service.SkillExecutionService.AuthorizedSkill(new cn.jia.agent.service.SkillExecutionService.Skill(
                        skillString(selected,"key"),skillString(selected,"version"),skillString(selected,"packageSha256"),(String)selected.get("manifestSha256")),binding));
            }
            var skill=new cn.jia.agent.entity.SkillExecutionEntity().setTenantId(scope.tenantId()).setClientId(scope.clientId()).setOwnerJiacn(scope.ownerJiacn())
                .setExecutionId(executionId).setSnapshotJson(skillJson(snapshot)).setSnapshotSha256(digest).setCreatedAt(now).setUpdatedAt(now)
                .setTaskSkillBindingJson(skillJson(bindings.stream().map(b->Map.of("skill",cn.jia.agent.skill.SkillManagementCodec.map("key",b.skill().key(),"version",b.skill().version(),"packageSha256",b.skill().packageSha256(),"manifestSha256",b.skill().manifestSha256()),"executionBinding",b.executionBinding())).toList()));
            if (meteredCaptureEnabled && fixed==null) row.setUsageMode("RESPONSE_V2").setCaptureProtocol("METERED_CAPTURE_V2");
            // Rollout controls observation only, never the permitted tools or the dispatch itself.
            if(meteredCaptureEnabled && task!=null && selections.isEmpty() && localArtifactMeteringProfile!=null
                    && localArtifactMeteringProfile.matches("[a-f0-9]{64}"))row.setCaptureProfileSha256(localArtifactMeteringProfile);
            if(task!=null){var imageProfile=initialActions.admit(new AgentTaskExecutionGrantService.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn()),task.taskId(),grantTarget,executionId,skillString(snapshot,"toolPolicyRef"),selections,skillObject(snapshot.get("outputs")),fixed);
                var actual=fixed!=null||dispatchCapture==null?null:dispatchCapture.forAuthorizedExecution(grantTarget,skillFence,executionId,bindings,snapshot);
                // A prior financial commitment is never joined to a different new dispatch group.
                if(actual!=null&&(imageProfile==null||imageProfile.equals(actual)))row.setUsageMode("RESPONSE_V2").setCaptureProtocol("METERED_CAPTURE_V2").setCaptureProfileSha256(actual);
            }
            executions.insert(row);skillExecutions.insertReady(skill);
            if(task!=null) executions.registerTaskMember(row,row.getCaptureProtocol()==null?null:
                    cn.jia.agent.service.usage.NativeCaptureEvidence.captureIdentity(executionId,runId));
            if (workDiscovery!=null) workDiscovery.afterCommit(new cn.jia.agent.entity.NativeConversationWorkAvailable(
                    scope.tenantId(),scope.clientId(),command.targetAgentId()),executionId);
            var stored=verifiedSkill(scope,executionId,false);
            for(var input:inputs)verifySkillInput(scope,row,input,stored.snapshot());
            return skillCreation(row,stored.row());
        };
        java.util.function.Function<AgentTaskMetaEntity,cn.jia.agent.service.SkillExecutionService.Creation> conversationAdmission=lockedTask->
                conversationAccess.withLockedAccessible(new WorkspaceConversationAccessService.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn()),
                        expectedScope.conversationId(),access->admit.apply(lockedTask,access));
        java.util.function.Supplier<cn.jia.agent.service.SkillExecutionService.Creation> accept=()->{
            if(task==null)return conversationAdmission.apply(null);
            return taskMutations.executeWithLockedTaskRootInOwnerScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),task.taskId(),root->{
                requireConversationRoot(root,scope,task.taskId(),command.targetAgentId(),task.assignmentRevision());
                return conversationAdmission.apply(root);
            });
        };
        if(executions.findByIdempotency(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),key)!=null)return accept.get();
        if(selections.isEmpty())return accept.get();
        var executor=assigneeAuthority.resolveForAssignment(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),command.targetAgentId());
        var runtimeScope=new cn.jia.agent.service.SkillCapabilityLookup.Scope(scope.tenantId(),scope.clientId(),executor.ownerJiacn(),command.targetAgentId());
        // Stable order avoids opposite lock order for concurrent multi-package admissions.
        var ordered=selections.stream().sorted(Comparator.comparing((Map<String,Object> i)->skillString(skillObject(i.get("skill")),"key")).thenComparing(i->skillString(skillObject(i.get("skill")),"installationId"))).toList();
        return admitNativeSkills(runtimeScope,ordered,0,accept);
    }
    private <T> T admitNativeSkills(cn.jia.agent.service.SkillCapabilityLookup.Scope scope,List<Map<String,Object>> selections,int index,java.util.function.Supplier<T> accept) {
        if(index==selections.size())return accept.get();
        if(skillManagement==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
        var selected=skillObject(selections.get(index).get("skill"));
        return skillManagement.admitNative(scope,skillString(selected,"key"),skillString(selected,"installationId"),()->admitNativeSkills(scope,selections,index+1,accept));
    }
    private static cn.jia.agent.service.SkillExecutionService.Creation skillCreation(PersonalWorkspaceExecutionEntity row,cn.jia.agent.entity.SkillExecutionEntity skill) {
        return new cn.jia.agent.service.SkillExecutionService.Creation(row.getExecutionId(),row.getTaskId(),row.getRunId(),row.getConversationId(),row.getTargetAgentId(),row.getExecutionState(),skill.getSnapshotSha256());
    }
    private WorkspaceConversationAccessService.ConversationView requireSkillConversationAccess(OwnerScope scope,PersonalWorkspaceExecutionEntity execution) {
        if(conversationAccess==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
        return requireSkillConversationScope(conversationAccess.requireAccessible(new WorkspaceConversationAccessService.Scope(
                scope.tenantId(),scope.clientId(),scope.ownerJiacn()),execution.getConversationId()),execution);
    }
    private static WorkspaceConversationAccessService.ConversationView requireSkillConversationScope(
            WorkspaceConversationAccessService.ConversationView access,PersonalWorkspaceExecutionEntity execution) {
        if(access==null||!same(access.conversationId(),execution.getConversationId())
                ||access.targetAgentIds()==null||!access.targetAgentIds().contains(execution.getTargetAgentId()))throw failure(Reason.NOT_FOUND);
        if(Objects.equals(6,execution.getExecutionProtocolVersion())&&"PRIVATE".equals(execution.getBusinessScope())) {
            if(!"private".equals(access.scopeType())||access.taskId()!=null||execution.getTaskId()!=null
                    ||!(same(access.scopeKey(),"agent:"+execution.getTargetAgentId()) || WorkspaceConversationAccessService.draftKeyValid(access.scopeKey())))throw failure(Reason.NOT_FOUND);
        } else if(!same(access.taskId(),execution.getTaskId())||!"bounty".equals(access.scopeType())
                ||!same(access.scopeKey(),"task:"+execution.getTaskId()))throw failure(Reason.NOT_FOUND);
        return access;
    }
    @Override public boolean observeActivity(RuntimeScope authenticated,String executionId,String runId,cn.jia.agent.service.SkillExecutionService.Activity a) {
        var scope=executionScope(authenticated,executionId,runId);nativeAuthentication(scope);
        if(a==null||a.waiting()==null||a.sequence()==null||!a.sequence().matches("[1-9][0-9]{0,8}"))throw failure(Reason.TASK_CONFLICT);
        return nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,execution->{
            requireConversationFence(scope,execution,a.fence(),false);
            if(!Objects.equals(6,execution.getExecutionProtocolVersion()) || execution.getTaskId()==null)throw failure(Reason.NOT_FOUND);
            requireSkillSnapshot(skillRow(skillOwner(scope),executionId,false),executionId,a.snapshotDigest());
            int changed=skillExecutions.activity(scope.tenantId(),scope.clientId(),execution.getOwnerJiacn(),execution.getTaskId(),executionId,
                a.fence().version(),Long.parseLong(a.sequence()),a.waiting(),System.currentTimeMillis());
            if(changed!=0 && projectionEvents!=null)projectionEvents.publishEvent(new cn.jia.chat.service.TaskActivityChanged(scope.tenantId(),scope.clientId(),execution.getOwnerJiacn(),execution.getTaskId()));
            return changed!=0;
        }));
    }
    @Override public <T> T withRunningSkills(RuntimeScope authenticated,String executionId,String runId,ConversationFence fence,
            String snapshotDigest,java.util.function.Function<RunningSkills,T> operation) {
        var scope=executionScope(authenticated,executionId,runId);
        requireSkillEnabled();
        var proof=AgentRuntimeAuthenticationService.requireProof(nativeAuthentication(scope));
        return nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,execution->{
            if(!Objects.equals(6,execution.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
            requireConversationFence(scope,execution,fence,false);
            var skill=skillRow(skillOwner(scope),executionId,true);
            requireSkillSnapshot(skill,executionId,snapshotDigest);
            if(!"RUNNING".equals(skill.getPhase()))throw failure(Reason.TASK_CONFLICT);
            var snapshot=skillMap(skill.getSnapshotJson());
            if(!NATIVE_DOMAIN_API_POLICY.equals(snapshot.get("toolPolicyRef")))throw failure(Reason.NOT_FOUND);
            requireCommandCapabilities(scope,execution,skill);
            var grant=new RunningSkills(scope,proof.installationId(),proof.hostId(),nativeSelections(snapshot),
                    "PRIVATE".equals(execution.getBusinessScope()) && execution.getTaskId()==null);
            var limit=DraftLimit.fromSnapshot(snapshot);
            if(limit==null)return operation.apply(grant);
            if(!grant.privateConversation() || !scope.ownerJiacn().equals(scope.executorOwnerJiacn())
                    || !(operation instanceof DraftOperation<T> constrained))throw failure(Reason.NOT_FOUND);
            return constrained.restricted(grant,limit);
        }));
    }
    private void requireCommandCapabilities(RuntimeScope scope,PersonalWorkspaceExecutionEntity execution,cn.jia.agent.entity.SkillExecutionEntity skill) {
        var snapshot=skillMap(skill.getSnapshotJson());
        boolean script=cn.jia.agent.service.SkillExecutionService.NATIVE_SKILL_SCRIPT_POLICY.equals(snapshot.get("toolPolicyRef"));
        // Retired command shapes are historical evidence, never instructions to replay.
        if(snapshot.containsKey("privateTools"))throw failure(Reason.NOT_FOUND);
        boolean domain=NATIVE_DOMAIN_API_POLICY.equals(snapshot.get("toolPolicyRef"));
        if (!script && !domain) return;
        if(nativeSkillScriptSessions==null||runtimeAuthentication==null)throw failure(Reason.NOT_FOUND);
        // Authentication stays in its owning agent boundary. Chat consumes the trusted fence
        // and checks its live registry/declaration; it must not import the authentication service.
        try {
            var proof=runtimeAuthentication.currentRegisteredProof(scope.tenantId(),scope.clientId(),scope.agentId());
            var expected=new AgentRuntimeAuthentication.Scope(scope.tenantId(),scope.clientId(),scope.executorOwnerJiacn(),scope.agentId(),scope.runtimeInstanceId());
            if(proof==null||!expected.equals(proof.scope()))throw failure(Reason.NOT_FOUND);
            var fence=new cn.jia.agent.service.AgentManagedSessionLookup.SessionFence(proof.installationId(),proof.hostId(),scope.runtimeInstanceId(),proof.sessionGeneration());
            if((domain && !nativeSkillScriptSessions.supportsDomain(scope,fence)) || (script && !nativeSkillScriptSessions.supports(scope,fence))
                    ||!proof.equals(runtimeAuthentication.currentRegisteredProof(scope.tenantId(),scope.clientId(),scope.agentId())))throw failure(Reason.NOT_FOUND);
        }catch(IllegalStateException|IllegalArgumentException unavailable){throw failure(Reason.NOT_FOUND);}
    }
    private cn.jia.agent.service.SkillExecutionService.Command skillCommand(RuntimeScope scope,PersonalWorkspaceExecutionEntity execution) {
        var skill=skillRow(skillOwner(scope),execution.getExecutionId(),false);if(!"READY".equals(skill.getPhase()))throw failure(Reason.NOT_FOUND);
        var snapshot=skillMap(skill.getSnapshotJson());
        requireCommandCapabilities(scope,execution,skill);
        verifiedNativeSkills(skillOwner(scope),scope.agentId(),snapshot,false);
        var bindings=new ArrayList<cn.jia.agent.service.SkillExecutionService.AuthorizedSkill>();
        if(skill.getTaskSkillBindingJson()==null)throw failure(Reason.TASK_CONFLICT);
        final List<?> stored;
        try {stored=V3_JSON.readValue(skill.getTaskSkillBindingJson(),List.class);}
        catch(tools.jackson.core.JacksonException invalid){throw failure(Reason.TASK_CONFLICT);}
        if(stored==null)throw failure(Reason.TASK_CONFLICT);
        var selections=nativeSelections(snapshot);
        if(stored.size()!=selections.size())throw failure(Reason.TASK_CONFLICT);
        for(int i=0;i<stored.size();i++) {
            var entry=skillObject(stored.get(i));var selected=skillObject(selections.get(i).get("skill"));
            var binding=skillObject(entry.get("executionBinding"));
            cn.jia.agent.skill.SkillManagementCodec.validateExecutionBinding(binding);
            if(!same(skillString(binding,"executionId"),execution.getExecutionId())||!same(skillString(binding,"skillInstallationId"),skillString(selected,"installationId"))
                    ||!same(skillString(binding,"scopeSha256"),plainSha(skillJson(nativeScope(snapshot).asMap())))||skillLong(binding.get("grantRevision"))!=execution.getGrantRevision()
                    ||!same(skillString(binding,"agentId"),execution.getTargetAgentId())||!same(skillString(binding,"skillKey"),skillString(selected,"key"))
                    ||!same(skillString(binding,"skillVersion"),skillString(selected,"version"))||!same(skillString(binding,"packageSha256"),skillString(selected,"packageSha256"))
                    ||!binding.containsKey("manifestSha256")||!selected.containsKey("manifestSha256")||!Objects.equals(binding.get("manifestSha256"),selected.get("manifestSha256")))throw failure(Reason.TASK_CONFLICT);
            bindings.add(new cn.jia.agent.service.SkillExecutionService.AuthorizedSkill(new cn.jia.agent.service.SkillExecutionService.Skill(
                    skillString(selected,"key"),skillString(selected,"version"),skillString(selected,"packageSha256"),(String)selected.get("manifestSha256")),binding));
        }
        // A distinct wire policy also makes pre-program Runtime versions fail closed.
        boolean program=snapshot.containsKey("fixedProgram"),direct=snapshot.containsKey("fixedCapability");
        String policy=direct?"NATIVE_CAPABILITY_V1":program?"NATIVE_PROGRAM_V1":skillString(snapshot,"toolPolicyRef");
        return new cn.jia.agent.service.SkillExecutionService.Command(6,execution.getExecutionId(),execution.getRunId(),nativeScope(snapshot),
            "pwe_cmd_"+plainSha("command\n"+execution.getExecutionId()),"pwe_msg_"+plainSha("message\n"+execution.getExecutionId()),
            List.copyOf(bindings),skill.getSnapshotSha256(),skillObject(snapshot.get(direct?"fixedCapability":program?"fixedProgram":"parameters")),execution.getInstruction(),
            skillInputs(snapshot).stream().map(i->skillString(i,"inputRef")).toList(),skillObject(snapshot.get("outputs")),policy,
            execution.getUsageMode(),execution.getCaptureProtocol());
    }
    @Override
    public cn.jia.agent.service.SkillExecutionService.Inputs inputs(RuntimeScope authenticatedScope,String executionId,String runId,ConversationFence fence) {
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        requireSkillEnabled();nativeAuthentication(scope);
        return nativeMutation(scope,()->withVerifiedRoot(scope,executionId,runId,true,false,false,(execution,verified)->{
            if(!Objects.equals(6,execution.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
            requireConversationFence(scope,execution,fence,false);
            var skill=verified.row();var snapshot=verified.snapshot();
            var inputs=skillInputs(snapshot);for(var input:inputs)verifySkillInput(skillOwner(scope),execution,input,snapshot);
            return new cn.jia.agent.service.SkillExecutionService.Inputs(6,execution.getExecutionId(),fence.version(),skill.getSnapshotSha256(),inputs.isEmpty(),inputs);
        }));
    }
    private record SkillInputPreparation(String executionId,String taskId,String conversationId,String snapshotDigest,Map<String,Object> input,long generation,String storageUri,String filename) { }
    @Override
    public RuntimeDownload inputContent(RuntimeScope authenticatedScope,String executionId,String runId,String inputRef,ConversationFence fence) {
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        requireSkillEnabled();nativeAuthentication(scope);id(inputRef,"inputRef",100);
        // Parallel readers must take the same identity -> task locks before and after IO.
        // Never hold either transaction across the stream open or transfer.
        var prepared=nativeMutation(scope,()->withVerifiedRoot(scope,executionId,runId,true,false,false,(execution,verified)->{
            if(!Objects.equals(6,execution.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
            requireConversationFence(scope,execution,fence,false);
            var skill=verified.row();var snapshot=verified.snapshot();
            var input=skillInputs(snapshot).stream().filter(i->inputRef.equals(i.get("inputRef"))).findFirst().orElseThrow(()->failure(Reason.NOT_FOUND));
            var version=verifySkillInput(skillOwner(scope),execution,input,snapshot);
            String uri=version==null?null:version.getStorageUri();
            String filename=version==null?null:version.getOriginalFilename();
            return new SkillInputPreparation(execution.getExecutionId(),execution.getTaskId(),execution.getConversationId(),skill.getSnapshotSha256(),input,nativeGeneration(snapshot),uri,filename);
        }));
        RuntimeDownload content;
        if(prepared.storageUri()!=null) {
            var stream=storage.openStream(storageScope(scope),prepared.storageUri(),skillString(prepared.input(),"sha256"),skillLong(prepared.input().get("byteLength")),skillString(prepared.input(),"contentMimeType"));
            content=new RuntimeDownload(prepared.filename(),skillString(prepared.input(),"contentMimeType"),skillString(prepared.input(),"sha256"),skillLong(prepared.input().get("byteLength")),stream);
        }else content=skillSourceAccess.open(skillOwner(scope),prepared.taskId(),prepared.conversationId(),prepared.generation(),prepared.input());
        try {
            if(content.byteLength()!=skillLong(prepared.input().get("byteLength"))||!same(content.sha256(),skillString(prepared.input(),"sha256"))
                    ||!same(content.contentMimeType(),skillString(prepared.input(),"contentMimeType")))throw failure(Reason.STORAGE_UNAVAILABLE);
            return nativeMutation(scope,()->withVerifiedRoot(scope,executionId,runId,true,false,false,(execution,verified)->{
                requireConversationFence(scope,execution,fence,false);var skill=verified.row();
                requireSkillSnapshot(skill,prepared.executionId(),prepared.snapshotDigest());verifySkillInput(skillOwner(scope),execution,prepared.input(),verified.snapshot());return content;
            }));
        } catch(RuntimeException | Error rejected) {
            try {content.close();} catch(java.io.IOException closeFailure) {rejected.addSuppressed(closeFailure);}
            throw rejected;
        }
    }
    private void requireSkillSnapshot(cn.jia.agent.entity.SkillExecutionEntity skill,String executionId,String digest) {
        if(!same(skill.getExecutionId(),executionId)||!same(skill.getSnapshotSha256(),digest))throw failure(Reason.TASK_CONFLICT);
    }
    @Override
    public cn.jia.agent.service.SkillExecutionService.EffectReceipt startEffect(RuntimeScope authenticatedScope,String executionId,String runId,String effectId,cn.jia.agent.service.SkillExecutionService.EffectStart command) {
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        requireSkillEnabled();nativeAuthentication(scope);id(effectId,"effectId",100);
        if(command==null||!sha(command.effectDigest()))throw failure(Reason.BAD_REQUEST);
        if(command.providerBindingRevision()!=null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
        return nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,execution->{
            requireConversationFence(scope,execution,command.fence(),false);if(!Objects.equals(6,execution.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
            var skill=skillRow(skillOwner(scope),execution.getExecutionId(),true);requireSkillSnapshot(skill,command.executionId(),command.snapshotDigest());
            var snapshot=skillMap(skill.getSnapshotJson());
            var effects=skillMap(skill.getEffectsJson());
            if(effects.containsKey(effectId)) {
                var effect=skillObject(effects.get(effectId));requireSkillEffect(effect,command.effectDigest(),command.providerBindingRevision());
                return skillEffectReceipt(effect,"START_RECORDED".equals(effect.get("status"))?"RECORDED":"UNKNOWN".equals(effect.get("status"))?"UNKNOWN":"KNOWN");
            }
            if(nativeTurnFailure(skill.getLastErrorCode()))throw failure(Reason.TASK_CONFLICT);
            if(!Set.of("RUNNING","WAITING_PROVIDER","RESULT_UNKNOWN").contains(skill.getPhase()))throw failure(Reason.TASK_CONFLICT);
            if(effects.values().stream().map(PersonalWorkspaceExecutionServiceImpl::skillObject).anyMatch(e->!Set.of("SUCCEEDED","FAILED").contains(e.get("status"))))throw failure(Reason.TASK_CONFLICT);
            verifiedNativeSkills(skillOwner(scope),scope.agentId(),snapshot,false);
            for(var input:skillInputs(snapshot))verifySkillInput(skillOwner(scope),execution,input,snapshot);
            var effect=new LinkedHashMap<String,Object>();effect.put("effectDigest",command.effectDigest());effect.put("bindingRevision",command.providerBindingRevision());
            effect.put("status","START_RECORDED");effect.put("providerRequestId",null);effect.put("providerIdempotencyKey",null);effect.put("resultDigest",null);
            var proof=AgentRuntimeAuthenticationService.requireProof(nativeAuthentication(scope));
            effect.put("ownerRuntimeFence",Map.of("runtimeInstanceId",scope.runtimeInstanceId(),"leaseVersion",command.fence().version(),"runtimeInstallationId",proof.installationId(),"hostId",proof.hostId(),"sessionGeneration",proof.sessionGeneration()));effects.put(effectId,effect);
            String phase=skill.getPhase();long version=skill.getVersion();skill.setEffectsJson(skillJson(effects)).setPhase("WAITING_PROVIDER");skillCas(skill,phase,version);
            return skillEffectReceipt(effect,"NEW");
        }));
    }
    private static void requireSkillEffect(Map<String,Object> effect,String digest,String revision) {
        if(!same(skillString(effect,"effectDigest"),digest)||!Objects.equals(effect.get("bindingRevision"),revision))throw failure(Reason.TASK_CONFLICT);
    }
    private static cn.jia.agent.service.SkillExecutionService.EffectReceipt skillEffectReceipt(Map<String,Object> effect,String disposition) {
        return new cn.jia.agent.service.SkillExecutionService.EffectReceipt(1,disposition,skillString(effect,"status"),(String)effect.get("providerRequestId"),(String)effect.get("resultDigest"));
    }
    @Override @Transactional(rollbackFor=Exception.class)
    public cn.jia.agent.service.SkillExecutionService.EffectReceipt recordEffect(RuntimeScope authenticatedScope,String executionId,String runId,String effectId,cn.jia.agent.service.SkillExecutionService.EffectResult command) {
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        requireSkillEnabled();nativeAuthentication(scope);id(effectId,"effectId",100);
        if(command==null||command.status()==null||!sha(command.effectDigest())||!Set.of("ACCEPTED","SUCCEEDED","FAILED","UNKNOWN").contains(command.status())
                ||command.resultDigest()!=null&&!sha(command.resultDigest())||"SUCCEEDED".equals(command.status())&&command.resultDigest()==null)throw failure(Reason.BAD_REQUEST);
        var delay=command.resumeAfterSeconds();
        if(delay!=null && (!"ACCEPTED".equals(command.status()) || delay<1 || delay>86400
                || command.providerRequestId()==null || command.resultDigest()!=null))throw failure(Reason.BAD_REQUEST);
        if(command.providerRequestId()!=null)id(command.providerRequestId(),"providerRequestId",100);
        return nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,false,true,execution->{
            requireConversationFence(scope,execution,command.fence(),"FAILED".equals(execution.getExecutionState()));if(!Objects.equals(6,execution.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
            var skill=skillRow(skillOwner(scope),execution.getExecutionId(),true);requireSkillSnapshot(skill,command.executionId(),command.snapshotDigest());
            var effects=skillMap(skill.getEffectsJson());var effect=skillObject(effects.get(effectId));requireSkillEffect(effect,command.effectDigest(),command.providerBindingRevision());
            String prior=skillString(effect,"status");
            if(Set.of("SUCCEEDED","FAILED").contains(prior)) {
                if(!prior.equals(command.status())||!Objects.equals(effect.get("providerRequestId"),command.providerRequestId())||!Objects.equals(effect.get("resultDigest"),command.resultDigest()))throw failure(Reason.TASK_CONFLICT);
                return skillEffectReceipt(effect,"KNOWN");
            }
            if("FAILED".equals(execution.getExecutionState()))throw failure(Reason.TASK_CONFLICT);
            if(!Set.of("WAITING_PROVIDER","RESULT_UNKNOWN","RUNNING").contains(skill.getPhase())||effect.get("providerRequestId")!=null&&!Objects.equals(effect.get("providerRequestId"),command.providerRequestId()))throw failure(Reason.TASK_CONFLICT);
            if(delay!=null) {
                if(effectScheduler==null)throw failure(Reason.CAPABILITY_UNAVAILABLE);
                if(!Set.of("START_RECORDED","ACCEPTED").contains(prior) || nativeTurnFailure(skill.getLastErrorCode()))throw failure(Reason.TASK_CONFLICT);
                long acceptedAt=System.currentTimeMillis();
                // A confirmed external operation is no longer new inbox work. Both the
                // compensation index and the initial lease endpoint already honor this pair.
                if(execution.getConversationProviderStartedAt()==null) {
                    execution.setConversationProviderStartedAt(acceptedAt).setConversationProviderLeaseVersion(command.fence().version());
                    executions.update(execution);
                }
                long due=acceptedAt+delay*1000L;
                effect.put("resumeAt",due);
                effectScheduler.reschedule(cn.jia.agent.schedules.SkillEffectWakeJob.key(scope.clientId(),executionId),due);
            } else if(effect.remove("resumeAt")!=null) {
                effectScheduler.cancel(cn.jia.agent.schedules.SkillEffectWakeJob.key(scope.clientId(),executionId));
            }
            effect.put("status",command.status());effect.put("providerRequestId",command.providerRequestId());effect.put("resultDigest",command.resultDigest());
            String phase=skill.getPhase();long version=skill.getVersion();
            boolean failedTurn=nativeTurnFailure(skill.getLastErrorCode());
            boolean unsettled=effects.values().stream().map(PersonalWorkspaceExecutionServiceImpl::skillObject)
                    .anyMatch(e->!Set.of("SUCCEEDED","FAILED").contains(e.get("status")));
            skill.setEffectsJson(skillJson(effects)).setPhase(failedTurn?(unsettled?"RESULT_UNKNOWN":"FAILED"):
                    ("UNKNOWN".equals(command.status())?"RESULT_UNKNOWN":"WAITING_PROVIDER"));skillCas(skill,phase,version);
            if(failedTurn&&!unsettled) {
                execution.setExecutionState("FAILED").setFailureCode(RUNTIME_FAILURE_CODE)
                        .setFailureMessage(RUNTIME_FAILURE_MESSAGE).setFailedAt(System.currentTimeMillis());executions.update(execution);
                signalProjectionAfterCommit(execution);
            }
            return skillEffectReceipt(effect,"UNKNOWN".equals(command.status())?"UNKNOWN":"KNOWN");
        }));
    }
    @Override @Transactional(rollbackFor=Exception.class)
    public cn.jia.agent.service.SkillExecutionService.ResumeReceipt resume(RuntimeScope authenticatedScope,String executionId,String runId,cn.jia.agent.service.SkillExecutionService.Resume command) {
        // A cancelled run cannot use the live grant (its version may have advanced).
        // Only its original authenticated executor may read this terminal fact. No lease,
        // effects, task data or work authority are returned via the evidence binding.
        validateRuntimeScope(authenticatedScope);nativeAuthentication(authenticatedScope);requireSkillEnabled();
        id(executionId,"executionId",100);id(runId,"runId",100);
        if(command==null)throw failure(Reason.BAD_REQUEST);
        var prior=executions.findForNativeUsageCost(authenticatedScope.tenantId(),authenticatedScope.clientId(),
                authenticatedScope.executorOwnerJiacn(),authenticatedScope.agentId(),executionId,runId);
        if(prior!=null && "CANCELLED".equals(prior.getExecutionState())) {
            requireNativeExecutionScope(prior);
            if(!same(prior.getExecutionId(),executionId)||!same(prior.getRunId(),runId)
                    ||!same(prior.getTenantId(),authenticatedScope.tenantId())||!same(prior.getClientId(),authenticatedScope.clientId())
                    ||!same(prior.getTargetAgentId(),authenticatedScope.agentId())||prior.getConversationLeaseToken()!=null
                    ||("PRIVATE".equals(prior.getBusinessScope())&&!same(prior.getOwnerJiacn(),authenticatedScope.executorOwnerJiacn())))
                throw failure(Reason.NOT_FOUND);
            var skill=skillRow(new OwnerScope(prior.getTenantId(),prior.getClientId(),prior.getOwnerJiacn()),executionId,false);
            requireSkillSnapshot(skill,command.executionId(),command.snapshotDigest());
            if(!"CANCELLED".equals(skill.getPhase())||skill.getResultManifestJson()!=null)throw failure(Reason.TASK_CONFLICT);
            return new cn.jia.agent.service.SkillExecutionService.ResumeReceipt(null,"CANCELLED",List.of(),null,Map.of(),null);
        }
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        return nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,true,true,execution->{
            if(!Objects.equals(6,execution.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
            var skill=skillRow(skillOwner(scope),execution.getExecutionId(),true);requireSkillSnapshot(skill,command.executionId(),command.snapshotDigest());
            String turnFailure=nativeTurnFailure(skill.getLastErrorCode())?skill.getLastErrorCode():null;
            var effects=skillMap(skill.getEffectsJson());
            var visible=new LinkedHashMap<String,Object>();
            for(var entry:effects.entrySet()) {
                var effect=new LinkedHashMap<>(skillObject(entry.getValue()));effect.remove("ownerRuntimeFence");visible.put(entry.getKey(),effect);
            }
            if("FAILED".equals(execution.getExecutionState())) {
                if(!"FAILED".equals(skill.getPhase())||skill.getResultManifestJson()!=null)throw failure(Reason.TASK_CONFLICT);
                return new cn.jia.agent.service.SkillExecutionService.ResumeReceipt(null,"FAILED",List.of(),null,visible,turnFailure);
            }
            if(skill.getResultManifestJson()==null&&turnFailure==null)requireCommandCapabilities(scope,execution,skill);
            long now=System.currentTimeMillis();boolean live=execution.getConversationLeaseExpiresAt()!=null&&execution.getConversationLeaseExpiresAt()>now;
            if(live&&!same(execution.getConversationLeaseRuntimeId(),scope.runtimeInstanceId()))throw failure(Reason.TASK_CONFLICT);
            if(!live) {
                long next=Math.addExact(Objects.requireNonNullElse(execution.getConversationLeaseVersion(),0L),1);
                if(next>MAX_SAFE_INTEGER)throw failure(Reason.TASK_CONFLICT);
                execution.setConversationLeaseVersion(next).setConversationLeaseToken(UUID.randomUUID().toString()).setConversationLeaseRuntimeId(scope.runtimeInstanceId()).setConversationLeaseExpiresAt(now+CONVERSATION_LEASE_MILLIS);executions.update(execution);
            }
            boolean unsettled=effects.values().stream().map(PersonalWorkspaceExecutionServiceImpl::skillObject)
                    .anyMatch(e->!Set.of("SUCCEEDED","FAILED").contains(e.get("status")));
            var result=skill.getResultManifestJson()==null?null:skillMap(skill.getResultManifestJson());
            if(turnFailure!=null&&(!unsettled||result!=null||!"RESULT_UNKNOWN".equals(skill.getPhase())))throw failure(Reason.TASK_CONFLICT);
            if(result==null&&!Set.of("READY","RUNNING","WAITING_PROVIDER","RESULT_UNKNOWN").contains(skill.getPhase()))throw failure(Reason.TASK_CONFLICT);
            if(result==null&&"READY".equals(skill.getPhase())) {
                long version=skill.getVersion();skill.setPhase("RUNNING");skillCas(skill,"READY",version);
            }
            List<String> allowed=result!=null?List.of("PROJECT_RESULT")
                    :unsettled?(nativeTurnFailure(skill.getLastErrorCode())?List.of("QUERY_EFFECT"):List.of("QUERY_EFFECT","RECOVER_LOCAL_RESULT"))
                    :List.of("EXECUTE","CONTINUE_EXECUTION","QUERY_EFFECT","RECOVER_LOCAL_RESULT","STAGE_OUTPUTS","COMMIT_RESULT");
            return new cn.jia.agent.service.SkillExecutionService.ResumeReceipt(conversationLease(execution),skill.getPhase(),allowed,result,visible,turnFailure);
        }));
    }
    @Override
    public cn.jia.agent.service.SkillExecutionService.ResultReceipt commitResult(RuntimeScope authenticatedScope,String executionId,String runId,String manifestId,cn.jia.agent.service.SkillExecutionService.ResultCommit command) {
        final RuntimeScope scope=executionScope(authenticatedScope,executionId,runId);
        requireSkillEnabled();nativeAuthentication(scope);id(manifestId,"manifestId",100);
        if(command==null||command.artifacts()==null||command.inputReceipts()==null||command.effectDependencies()==null||!sha(command.snapshotDigest()))throw failure(Reason.BAD_REQUEST);
        var artifactIds=new LinkedHashSet<String>();for(var output:command.artifacts()) {
            if(output==null||!artifactIds.add(output.outputId())||!sha(output.sha256())||output.byteLength()<0||output.byteLength()>MAX_SAFE_INTEGER)throw failure(Reason.BAD_REQUEST);id(output.outputId(),"outputId",100);
        }
        final Object data;
        try {data=command.data()==null?null:V3_JSON.readValue(skillJson(command.data()),Object.class);}
        catch(tools.jackson.core.JacksonException invalid){throw failure(Reason.BAD_REQUEST);}
        var artifacts=List.copyOf(command.artifacts());
        for(var effect:command.effectDependencies())id(effect,"effectId",100);
        var dependencies=List.copyOf(command.effectDependencies());
        if(new LinkedHashSet<>(dependencies).size()!=dependencies.size())throw failure(Reason.BAD_REQUEST);
        var envelope=new LinkedHashMap<String,Object>();envelope.put("schemaVersion",2);envelope.put("data",data);
        envelope.put("effectDependencies",dependencies);
        envelope.put("artifacts",artifacts.stream().map(a->Map.of("outputId",a.outputId(),"sha256",a.sha256(),"byteLength",a.byteLength())).toList());
        envelope.put("inputReceipts",command.inputReceipts().stream().map(r->{
            if(r==null||r.inputRef()==null||r.carrier()==null||!sha(r.sha256())||!Set.of("native-text","native-image","native-audio","parsed-text","provider-image","local-file").contains(r.carrier())||!"DELIVERED".equals(r.delivery()))throw failure(Reason.BAD_REQUEST);
            return Map.of("inputRef",r.inputRef(),"sha256",r.sha256(),"carrier",r.carrier(),"delivery",r.delivery());
        }).toList());
        String digest=plainSha(skillJson(envelope));if(!same("manifest_"+digest,manifestId))throw failure(Reason.BAD_REQUEST);envelope.put("resultDigest",digest);envelope.put("manifestId",manifestId);
        // MySQL JSON can reformat objects on read. Compare complete canonical envelopes, not storage spelling.
        String canonicalEnvelope=skillJson(envelope);
        var preparation=nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,true,false,execution->{
            if(!Objects.equals(6,execution.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
            requireConversationFence(scope,execution,command.fence(),"RESULT_COMMITTED".equals(execution.getExecutionState()));
            var skill=skillRow(skillOwner(scope),execution.getExecutionId(),true);requireSkillSnapshot(skill,execution.getExecutionId(),command.snapshotDigest());
            if(skill.getResultManifestJson()!=null) {
                if(!same(skillJson(skillMap(skill.getResultManifestJson())),canonicalEnvelope))throw failure(Reason.OUTPUT_CONFLICT);
                return new ArrayList<PreparedNativeOutput>();
            }
            if(nativeTurnFailure(skill.getLastErrorCode())||!Set.of("RUNNING","WAITING_PROVIDER","RESULT_UNKNOWN","READY").contains(skill.getPhase()))throw failure(Reason.TASK_CONFLICT);
            var snapshot=skillMap(skill.getSnapshotJson());var spec=skillObject(snapshot.get("outputs"));
            var frozenInputs=skillInputs(snapshot);var receiptRefs=new LinkedHashSet<String>();
            if(frozenInputs.size()!=command.inputReceipts().size())throw failure(Reason.BAD_REQUEST);
            for(var receipt:command.inputReceipts()) {
                if(!receiptRefs.add(receipt.inputRef())||frozenInputs.stream().noneMatch(i->same(skillString(i,"inputRef"),receipt.inputRef())&&same(skillString(i,"sha256"),receipt.sha256())))throw failure(Reason.BAD_REQUEST);
            }
            if(Boolean.TRUE.equals(spec.get("artifactsRequired"))&&artifacts.isEmpty()||!Boolean.TRUE.equals(spec.get("multiple"))&&artifacts.size()>1)throw failure(Reason.BAD_REQUEST);
            var schema=spec.get("dataSchema");
            if(schema==null&&data!=null)throw failure(Reason.BAD_REQUEST);
            if(schema!=null)skillCodec.validateParameters(skillCodec.parseJson(skillJson(schema).getBytes(StandardCharsets.UTF_8)),skillJson(data).getBytes(StandardCharsets.UTF_8));
            requireNativeResultEffects(skill,dependencies);
            var outputs=executions.lockOutputs(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),execution.getExecutionId());
            if(outputs.size()!=artifacts.size())throw failure(Reason.OUTPUT_CONFLICT);
            var prepared=new ArrayList<PreparedNativeOutput>();
            for(var declaration:artifacts) {
                var output=outputs.stream().filter(o->declaration.outputId().equals(o.getOutputId())).findFirst().orElseThrow(()->failure(Reason.OUTPUT_MISSING));
                if(!same(declaration.sha256(),output.getContentHash())||!Objects.equals(declaration.byteLength(),output.getByteLength())||!"STAGED".equals(output.getOutputState())
                        ||!"CONVERSATION".equals(output.getOutputPurpose())||!((List<?>)spec.get("mimeTypes")).contains(output.getContentMimeType()))throw failure(Reason.OUTPUT_CONFLICT);
                prepared.add(preparedOutput(output));
            }
            return prepared;
        }));
        for(var output:preparation) {
            var stored=output.stored();
            try(var verified=storage.openStream(storageScope(scope),stored.storageUri(),stored.sha256(),stored.byteLength(),stored.mimeType())) {
                // The storage adapter verifies before returning; do not materialize an unused byte[].
            } catch(java.io.IOException failure) { throw failure(Reason.STORAGE_UNAVAILABLE); }
        }
        return nativeMutation(scope,()->withConversationRoot(scope,executionId,runId,true,true,false,execution->{
            requireConversationFence(scope,execution,command.fence(),"RESULT_COMMITTED".equals(execution.getExecutionState()));
            var skill=skillRow(skillOwner(scope),execution.getExecutionId(),true);requireSkillSnapshot(skill,execution.getExecutionId(),command.snapshotDigest());
            if(skill.getResultManifestJson()!=null) {
                if(!same(skillJson(skillMap(skill.getResultManifestJson())),canonicalEnvelope)||!"RESULT_COMMITTED".equals(execution.getExecutionState()))throw failure(Reason.OUTPUT_CONFLICT);
                return new cn.jia.agent.service.SkillExecutionService.ResultReceipt(manifestId,execution.getExecutionState(),skill.getPhase(),digest);
            }
            if(nativeTurnFailure(skill.getLastErrorCode())||!Set.of("RUNNING","WAITING_PROVIDER","RESULT_UNKNOWN","READY").contains(skill.getPhase()))throw failure(Reason.TASK_CONFLICT);
            requireNativeResultEffects(skill,dependencies);
            if(executions.lockOutputs(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),execution.getExecutionId()).size()!=preparation.size())throw failure(Reason.OUTPUT_CONFLICT);
            for(var prepared:preparation) {
                var output=executions.lockOutput(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),execution.getExecutionId(),prepared.outputId());requirePreparedOutput(prepared,output);
                requireConversationOutputState(execution,output);
                if(!"STAGED".equals(output.getOutputState()))throw failure(Reason.OUTPUT_CONFLICT);
                output.setOutputState("COMMITTED").setCommittedAt(System.currentTimeMillis());executions.updateOutput(output);
            }
            String phase=skill.getPhase();long version=skill.getVersion();
            if("READY".equals(phase))throw failure(Reason.TASK_CONFLICT);
            skill.setPhase("RESULT_READY").setResultManifestJson(canonicalEnvelope);skillCas(skill,phase,version);
            skill.setPhase("ARCHIVING");skillCas(skill,"RESULT_READY",skill.getVersion());
            execution.setExecutionState("RESULT_COMMITTED");executions.update(execution);
            signalProjectionAfterCommit(execution);
            return new cn.jia.agent.service.SkillExecutionService.ResultReceipt(manifestId,"RESULT_COMMITTED","ARCHIVING",digest);
        }));
    }
    private void requireNativeResultEffects(cn.jia.agent.entity.SkillExecutionEntity skill,List<String> dependencies) {
        var effects=skillMap(skill.getEffectsJson());
        // Unresolved external facts cannot be hidden by declaring a final result independent.
        for(var effect:effects.values())if(!Set.of("SUCCEEDED","FAILED").contains(skillObject(effect).get("status")))throw failure(Reason.TASK_CONFLICT);
        for(var dependency:dependencies)if(!effects.containsKey(dependency)||!"SUCCEEDED".equals(skillObject(effects.get(dependency)).get("status")))throw failure(Reason.TASK_CONFLICT);
    }
    @Override @Transactional(readOnly=true)
    public cn.jia.agent.service.SkillExecutionService.ResultView result(OwnerScope scope,String executionId) {
        validateOwnerScope(scope);id(executionId,"executionId",100);requireSkillEnabled();
        var execution=executions.find(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),executionId);
        if(execution==null||!resultProtocol(execution))throw failure(Reason.NOT_FOUND);
        requireSkillConversationAccess(scope,execution);var skill=skillRow(scope,executionId,false);
        if(!Objects.equals(6,execution.getExecutionProtocolVersion())&&(!"RESULT_COMMITTED".equals(execution.getExecutionState())||!"COMPLETE".equals(skill.getPhase())||skill.getResultManifestJson()==null))throw failure(Reason.NOT_FOUND);
        if(Set.of("ARCHIVING","COMPLETE").contains(skill.getPhase())&&!"RESULT_COMMITTED".equals(execution.getExecutionState()))throw failure(Reason.TASK_CONFLICT);
        var manifest=skill.getResultManifestJson()==null?null:skillMap(skill.getResultManifestJson());
        if(manifest!=null&&!Integer.valueOf(Objects.equals(4,execution.getExecutionProtocolVersion())?1:2).equals(manifest.get("schemaVersion")))throw failure(Reason.TASK_CONFLICT);
        return new cn.jia.agent.service.SkillExecutionService.ResultView(executionId,execution.getExecutionState(),skill.getPhase(),skill.getLastErrorCode(),skill.getSnapshotSha256(),skill.getVersion(),manifest);
    }
    @Override @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY,rollbackFor=Exception.class)
    public String cancel(OwnerScope scope,String executionId) {
        validateOwnerScope(scope);id(executionId,"executionId",100);
        var candidate=executions.find(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),executionId);
        if(candidate==null||!Objects.equals(6,candidate.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
        return withOwnerConversationRoot(scope,executionId,candidate.getRunId(),false,execution->{
            if(Set.of("RESULT_COMMITTED","FAILED","INPUTS_REVOKED","CANCELLED").contains(execution.getExecutionState())) {
                return execution.getExecutionState();
            }
            if(!"QUEUED".equals(execution.getExecutionState()))throw failure(Reason.TASK_CONFLICT);
            var skill=skillRow(scope,executionId,true);String phase=skill.getPhase();long version=skill.getVersion();
            if(!Set.of("READY","RUNNING","WAITING_PROVIDER","RESULT_UNKNOWN","RESULT_READY").contains(phase))throw failure(Reason.TASK_CONFLICT);
            // Preserve effect receipts and uncertainty. Only future local work/commits are revoked.
            skill.setPhase("CANCELLED");if(skill.getLastErrorCode()==null)skill.setLastErrorCode("EXECUTION_CANCELLED");
            skillCas(skill,phase,version);
            if(!executions.cancelLockedExecution(execution,System.currentTimeMillis()))throw failure(Reason.TASK_CONFLICT);
            execution.setExecutionState("CANCELLED").setConversationLeaseToken(null)
                    .setConversationLeaseRuntimeId(null).setConversationLeaseExpiresAt(null);
            signalProjectionAfterCommit(execution);return "CANCELLED";
        });
    }

    @Override @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY,rollbackFor=Exception.class)
    public void markProjected(OwnerScope scope,String executionId,String expectedResultDigest) {
        validateOwnerScope(scope);if(!sha(expectedResultDigest))throw failure(Reason.BAD_REQUEST);
        var candidate=executions.find(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),executionId);if(candidate==null||!Objects.equals(6,candidate.getExecutionProtocolVersion()))throw failure(Reason.NOT_FOUND);
        withOwnerConversationRoot(scope,executionId,candidate.getRunId(),execution->{
            if(execution==null||!"RESULT_COMMITTED".equals(execution.getExecutionState()))throw failure(Reason.TASK_CONFLICT);
            var skill=skillRow(scope,executionId,true);if(skill.getResultManifestJson()==null||!same(expectedResultDigest,skillString(skillMap(skill.getResultManifestJson()),"resultDigest")))throw failure(Reason.TASK_CONFLICT);
            if("COMPLETE".equals(skill.getPhase()))return null;
            if(!"ARCHIVING".equals(skill.getPhase()))throw failure(Reason.TASK_CONFLICT);
            long version=skill.getVersion();skill.setPhase("COMPLETE");skillCas(skill,"ARCHIVING",version);return null;
        });
    }

}
