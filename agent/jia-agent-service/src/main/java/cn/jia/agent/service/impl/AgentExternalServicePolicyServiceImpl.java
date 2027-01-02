package cn.jia.agent.service.impl;

import cn.jia.agent.dao.*;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.*;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import static cn.jia.agent.service.AgentTaskExecutionGrantException.Reason.*;

@Named
public class AgentExternalServicePolicyServiceImpl implements AgentExternalServicePolicyService {
    private final AgentExternalServicePolicyDao policies;
    private final AgentIdentityService identities;
    private final AgentTaskMetaDao tasks;
    private final AgentTaskExecutionGrantDao grants;
    private final AgentRuntimeDao runtimes;
    private TaskDeliberationRuntimeLookup deliberationRuntime = scope -> false;
    @org.springframework.beans.factory.annotation.Autowired
    public void setDeliberationRuntime(TaskDeliberationRuntimeLookup runtime) {
        this.deliberationRuntime = Objects.requireNonNull(runtime);
    }

    @Inject public AgentExternalServicePolicyServiceImpl(AgentExternalServicePolicyDao policies,
            AgentIdentityService identities,AgentTaskMetaDao tasks,AgentTaskExecutionGrantDao grants,AgentRuntimeDao runtimes) {
        this.policies=policies;this.identities=identities;this.tasks=tasks;this.grants=grants;this.runtimes=runtimes;
    }
    public Policy read(AgentTaskExecutionGrantService.Scope scope,String agent) {
        var identity=owned(scope,agent);
        return view(agent,policies.latest(scope.tenantId(),scope.clientId(),agent,identity.getBindingId()));
    }
    @Transactional(rollbackFor=Exception.class)
    public Policy write(AgentTaskExecutionGrantService.Scope scope,String agent,String key,boolean enabled,long expected) {
        exact(key,100);if(expected<0 || expected==Long.MAX_VALUE) throw failure(BAD_REQUEST);
        var identity=owned(scope,agent);
        identities.lockActiveCanonicalAgentIdsInScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),List.of(agent));
        String hash=digest(scope,agent,identity.getBindingId(),expected,enabled);
        var replay=policies.receiptForUpdate(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),key);
        if(replay!=null) {
            if(!agent.equals(replay.getAgentId()) || !hash.equals(replay.getRequestHash())) throw failure(IDEMPOTENCY_CONFLICT);
            return view(agent,replay);
        }
        var current=policies.latestForUpdate(scope.tenantId(),scope.clientId(),agent,identity.getBindingId());
        long revision=current==null?0:current.getRevision();
        if(revision!=expected) throw failure(CONFLICT);
        var row=new AgentExternalServicePolicyEntity().setTenantId(scope.tenantId()).setClientId(scope.clientId())
                .setProviderOwnerJiacn(scope.ownerJiacn()).setAgentId(agent).setBindingId(identity.getBindingId())
                .setRevision(expected+1).setExpectedRevision(expected).setEnabled(enabled).setIdempotencyKey(key)
                .setRequestHash(hash).setCreatedAt(System.currentTimeMillis());
        policies.insert(row);return view(agent,row);
    }
    public Policy receipt(AgentTaskExecutionGrantService.Scope scope,String agent,String key) {
        exact(key,100);owned(scope,agent);
        var row=policies.receipt(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),key);
        if(row==null || !agent.equals(row.getAgentId())) throw failure(NOT_FOUND);
        return view(agent,row);
    }
    private record Page(List<AgentExternalServicePolicyDao.CandidateRow> rows,String next) {}
    private Page page(AgentTaskExecutionGrantService.Scope scope,String task,String after,int size) {
        requireTask(scope,task);if(size<1||size>100) throw failure(BAD_REQUEST);
        if(after==null) after="";else if(!after.isEmpty()) exact(after,100);
        var rows=policies.candidates(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),after,size+1);
        boolean more=rows.size()>size;
        var page=rows.subList(0,Math.min(size,rows.size()));
        return new Page(page,more?page.getLast().agentId():null);
    }
    public Candidates candidates(AgentTaskExecutionGrantService.Scope scope,String task,String after,int size) {
        var page=page(scope,task,after,size);
        var ready=candidateReadiness(scope,page.rows());
        return new Candidates(page.rows().stream().map(i->candidateSummary(scope,i,ready)).toList(),page.next());
    }
    public CandidateIds candidateIds(AgentTaskExecutionGrantService.Scope scope,String task,String after,int size) {
        var page=page(scope,task,after,size);
        return new CandidateIds(page.rows().stream().map(AgentExternalServicePolicyDao.CandidateRow::agentId).toList(),page.next());
    }
    public List<AgentTaskAssigneeCandidateDTO> recommendationCandidates(AgentTaskExecutionGrantService.Scope scope,String task) {
        requireTask(scope,task);
        var authorized=new ArrayList<AgentExternalServicePolicyDao.CandidateRow>();
        String after="";
        for (;;) {
            // Same SQL authority as the public picker: active binding, same scope, owned or external opt-in.
            var rows=policies.candidates(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),after,101);
            var page=rows.subList(0,Math.min(100,rows.size()));
            authorized.addAll(page);
            if(rows.size()<=100)break;
            String next=page.getLast().agentId();
            if(next.equals(after))throw new IllegalStateException("Candidate pagination did not advance");
            after=next;
        }
        // A registration from an early page may disappear while later pages are being read.
        var ready=candidateReadiness(scope,authorized);
        return authorized.stream().map(row->new AgentTaskAssigneeCandidateDTO(
                candidateSummary(scope,row,ready),List.of(),row.ownerJiacn())).toList();
    }
    private Set<TaskDeliberationRuntimeLookup.Scope> candidateReadiness(AgentTaskExecutionGrantService.Scope scope,
            List<AgentExternalServicePolicyDao.CandidateRow> rows) {
        var targets=new HashSet<TaskDeliberationRuntimeLookup.Scope>();
        for(var row:rows) if(row.status()!=null) targets.add(executorScope(scope,row));
        return targets.isEmpty()?Set.of():deliberationRuntime.readyScopes(targets);
    }
    private static TaskDeliberationRuntimeLookup.Scope executorScope(AgentTaskExecutionGrantService.Scope scope,
            AgentExternalServicePolicyDao.CandidateRow row) {
        return new TaskDeliberationRuntimeLookup.Scope(scope.tenantId(),scope.clientId(),row.ownerJiacn(),row.agentId());
    }
    private AgentTaskTargetSummaryDTO candidateSummary(AgentTaskExecutionGrantService.Scope scope,AgentExternalServicePolicyDao.CandidateRow row,
            Set<TaskDeliberationRuntimeLookup.Scope> readyScopes) {
        boolean ready=row.status()!=null && readyScopes.contains(executorScope(scope,row));
        return new AgentTaskTargetSummaryDTO(row.agentId(),row.displayName(),null,
                scope.ownerJiacn().equals(row.ownerJiacn()),ready?row.status():"unavailable");
    }
    public List<QuoteTarget> quoteTargets(AgentTaskExecutionGrantService.Scope scope,String task,List<String> ids,boolean locking){
        if(locking && !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Missing quote transaction");
        requireTask(scope,task);var ordered=new java.util.TreeSet<>(ids);var keys=List.copyOf(ordered);var byId=new java.util.HashMap<String,QuoteTarget>();
        for(int i=0;i<keys.size();i+=128){var chunk=keys.subList(i,Math.min(i+128,keys.size()));
            for(var row:policies.selected(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),chunk,locking)){
                if(row.revision()==null)continue;
                if(ordered.contains(row.agent()) && byId.put(row.agent(),new QuoteTarget(row.agent(),row.provider(),row.binding(),row.revision()))!=null)throw new IllegalStateException("Ambiguous quote target");
            }}
        return keys.stream().map(byId::get).filter(Objects::nonNull).toList();
    }
    public AgentTaskTargetSummaryDTO assignedTarget(AgentTaskExecutionGrantService.Scope scope,String task) {
        requireTask(scope,task);
        var grant=grants.findActiveByTask(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),task);
        if(grant==null) return null;
        var identity=policies.identity(scope.tenantId(),scope.clientId(),grant.getTargetAgentId());
        if(identity==null || identity.getBindingId()==null || !Objects.equals(identity.getOwnerJiacn(),grant.getExecutorOwnerJiacn())
                || !Objects.equals(identity.getBindingId(),grant.getExecutorBindingId())) return null;

        var profile=runtimes.findBoundDisplay(scope.tenantId(),scope.clientId(),identity.getOwnerJiacn(),
                identity.getCanonicalAgentId(),identity.getBindingId());
        // Public profile source is optional. Never expose the internal login as a nickname.
        return new AgentTaskTargetSummaryDTO(identity.getCanonicalAgentId(),profile!=null?profile.name():identity.getCanonicalAgentId(),
                null,scope.ownerJiacn().equals(identity.getOwnerJiacn()),
                profile!=null && "ACTIVE".equals(identity.getLifecycleStatus())?profile.status():"unavailable");
    }
    private AgentIdentityRegistryEntity owned(AgentTaskExecutionGrantService.Scope scope,String agent) {
        exact(agent,100);var i=policies.identity(scope.tenantId(),scope.clientId(),agent);
        if(i==null || !scope.ownerJiacn().equals(i.getOwnerJiacn()) || i.getBindingId()==null
                || !scope.tenantId().equals(i.getTenantId()) || !scope.clientId().equals(i.getClientId())) throw failure(NOT_FOUND);
        identities.requireCanonicalAgentIdInScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),agent);
        return i;
    }
    private void requireTask(AgentTaskExecutionGrantService.Scope scope,String task) {
        exact(task,100);
        if (!tasks.existsInOwnerScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),task)) throw failure(NOT_FOUND);
    }
    private static Policy view(String agent,AgentExternalServicePolicyEntity row) {
        return new Policy(agent,row!=null&&Boolean.TRUE.equals(row.getEnabled()),row==null?"0":row.getRevision().toString());
    }
    private static String digest(AgentTaskExecutionGrantService.Scope scope,String agent,long binding,long expected,boolean enabled) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            ("EXTERNAL_POLICY_V1\n"+scope.tenantId()+"\n"+scope.clientId()+"\n"+scope.ownerJiacn()+"\n"+agent+"\n"+binding+"\n"+expected+"\n"+enabled).getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void exact(String v,int n) { if(v==null||v.isBlank()||!v.equals(v.strip())||v.length()>n||v.chars().anyMatch(Character::isISOControl)) throw failure(BAD_REQUEST); }
    private static AgentTaskExecutionGrantException failure(AgentTaskExecutionGrantException.Reason reason) {
        return new AgentTaskExecutionGrantException(reason,"Agent service policy operation was not accepted");
    }
}
