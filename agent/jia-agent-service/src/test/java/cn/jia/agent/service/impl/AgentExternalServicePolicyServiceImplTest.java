package cn.jia.agent.service.impl;

import cn.jia.agent.dao.*;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.util.*;

class AgentExternalServicePolicyServiceImplTest {
    final AgentExternalServicePolicyDao policies=mock(AgentExternalServicePolicyDao.class);
    final AgentIdentityService identities=mock(AgentIdentityService.class);
    final AgentTaskMetaDao tasks=mock(AgentTaskMetaDao.class);
    final AgentTaskExecutionGrantDao grants=mock(AgentTaskExecutionGrantDao.class);
    final AgentRuntimeDao runtimes=mock(AgentRuntimeDao.class);
    final AgentExternalServicePolicyServiceImpl service=new AgentExternalServicePolicyServiceImpl(policies,identities,tasks,grants,runtimes);
    final AgentTaskExecutionGrantService.Scope owner=new AgentTaskExecutionGrantService.Scope("0","client","B");
    final Map<String,AgentExternalServicePolicyEntity> latest=new HashMap<>(),receipts=new HashMap<>();
    @BeforeEach void setup() {
        for(String agent:List.of("one","two")) {
            var i=new AgentIdentityRegistryEntity().setCanonicalAgentId(agent).setCanonicalType("OPAQUE").setOwnerJiacn("B").setBindingId(agent.equals("one")?1L:2L).setLifecycleStatus("ACTIVE");
            i.setTenantId("0");i.setClientId("client");when(policies.identity("0","client",agent)).thenReturn(i);
        }
        when(policies.latest(eq("0"),eq("client"),anyString(),anyLong())).thenAnswer(i->latest.get(i.getArgument(2)));
        when(policies.receipt(eq("0"),eq("client"),eq("B"),anyString())).thenAnswer(i->receipts.get(i.getArgument(3)));
        when(policies.latestForUpdate(eq("0"),eq("client"),anyString(),anyLong())).thenAnswer(i->latest.get(i.getArgument(2)));
        when(policies.receiptForUpdate(eq("0"),eq("client"),eq("B"),anyString())).thenAnswer(i->receipts.get(i.getArgument(3)));
        doAnswer(i->{AgentExternalServicePolicyEntity row=i.getArgument(0);latest.put(row.getAgentId(),row);receipts.put(row.getIdempotencyKey(),row);return null;}).when(policies).insert(any());
    }
    @Test void onlineCandidateWithoutNativeReadinessIsUnavailableAndCanRecover() {
        when(tasks.existsInOwnerScope("0","client","B","task")).thenReturn(true);
        var row=new AgentExternalServicePolicyDao.CandidateRow("external-agent","executor-owner","Agent","online");
        when(policies.candidates("0","client","B","",101)).thenReturn(List.of(row));
        assertEquals("unavailable", service.recommendationCandidates(owner,"task").getFirst().target().availability());
        service.setDeliberationRuntime(executor -> executor.equals(new TaskDeliberationRuntimeLookup.Scope(
                "0", "client", "executor-owner", "external-agent")));
        assertEquals("online", service.recommendationCandidates(owner,"task").getFirst().target().availability());
    }

    @Test void discoveryCursorChecksTaskOwnershipWithoutLoadingPublicReadiness() {
        var live=mock(TaskDeliberationRuntimeLookup.class); service.setDeliberationRuntime(live);
        assertThrows(AgentTaskExecutionGrantException.class,()->service.candidateIds(owner,"foreign",null,1));
        verifyNoInteractions(policies);
        when(tasks.existsInOwnerScope("0","client","B","task")).thenReturn(true);
        var a=new AgentExternalServicePolicyDao.CandidateRow("a","owner-a","A","online");
        var b=new AgentExternalServicePolicyDao.CandidateRow("b","owner-b","B","online");
        when(policies.candidates("0","client","B","",2)).thenReturn(List.of(a,b));
        when(policies.candidates("0","client","B","a",2)).thenReturn(List.of(b));
        assertEquals(new AgentExternalServicePolicyService.CandidateIds(List.of("a"),"a"),service.candidateIds(owner,"task",null,1));
        assertEquals(new AgentExternalServicePolicyService.CandidateIds(List.of("b"),null),service.candidateIds(owner,"task","a",1));
        verifyNoInteractions(live);
        assertEquals("a",service.candidates(owner,"task",null,1).nextAfterAgentId());
        verify(live).readyScopes(Set.of(new TaskDeliberationRuntimeLookup.Scope("0","client","owner-a","a")));
    }

    @Test void independentSwitchesDefaultOffAndOriginalReceiptSurvivesLaterWrites() {
        assertFalse(service.read(owner,"one").enabled());
        var first=service.write(owner,"one","key-1",true,0);
        assertTrue(first.enabled());assertFalse(service.read(owner,"two").enabled());
        service.write(owner,"one","key-2",false,1);
        assertFalse(service.read(owner,"one").enabled());
        assertEquals(first,service.write(owner,"one","key-1",true,0));
        assertEquals(first,service.receipt(owner,"one","key-1"));
        verify(policies,times(2)).insert(any());verifyNoInteractions(runtimes);
    }
    @Test void staleRevisionAndChangedReplayAreConflictsAndOtherOwnerCannotWrite() {
        service.write(owner,"one","key",true,0);
        assertEquals(409,assertThrows(AgentTaskExecutionGrantException.class,()->service.write(owner,"one","new-key",false,0)).status());
        assertEquals(409,assertThrows(AgentTaskExecutionGrantException.class,()->service.write(owner,"one","key",false,0)).status());
        assertEquals(404,assertThrows(AgentTaskExecutionGrantException.class,()->service.write(new AgentTaskExecutionGrantService.Scope("0","client","C"),"one","c-key",true,0)).status());
    }
    @Test void assignedDisplayUsesOnlyTheGrantedBindingAndDoesNotImplyReadiness() {
        var buyer=new AgentTaskExecutionGrantService.Scope("tenant","client","buyer");
        when(tasks.existsInOwnerScope("tenant","client","buyer","task")).thenReturn(true);
        var grant=new AgentTaskExecutionGrantEntity().setTargetAgentId("one").setExecutorOwnerJiacn("provider").setExecutorBindingId(7L);
        when(grants.findActiveByTask("tenant","client","buyer","task")).thenReturn(grant);
        var identity=new AgentIdentityRegistryEntity().setCanonicalAgentId("one").setOwnerJiacn("provider").setBindingId(7L).setLifecycleStatus("ACTIVE");
        when(policies.identity("tenant","client","one")).thenReturn(identity);
        var display=new AgentRuntimeDao.BoundDisplay("public-name","online");
        when(runtimes.findBoundDisplay("tenant","client","provider","one",7L)).thenReturn(display,display,null);
        assertEquals(new AgentTaskTargetSummaryDTO("one","public-name",null,false,"online"),service.assignedTarget(buyer,"task"));
        identity.setLifecycleStatus("PROVISIONED");
        assertEquals("unavailable",service.assignedTarget(buyer,"task").availability());
        identity.setLifecycleStatus("ACTIVE");
        assertEquals(new AgentTaskTargetSummaryDTO("one","one",null,false,"unavailable"),service.assignedTarget(buyer,"task"));
        identity.setBindingId(8L);
        assertNull(service.assignedTarget(buyer,"task"));
        verify(runtimes,times(3)).findBoundDisplay("tenant","client","provider","one",7L);
        verifyNoMoreInteractions(runtimes);
    }

    @Test void taskAuthorityIsRecheckedBeforeEveryCandidateAndPriceRead() {
        when(tasks.existsInOwnerScope("0","client","B","task")).thenReturn(true,false);
        assertTrue(service.recommendationCandidates(owner,"task").isEmpty());
        assertEquals(404,assertThrows(AgentTaskExecutionGrantException.class,()->service.recommendationCandidates(owner,"task")).status());
        assertEquals(404,assertThrows(AgentTaskExecutionGrantException.class,()->service.quoteTargets(owner,"task",List.of("one"),false)).status());
        assertEquals(404,assertThrows(AgentTaskExecutionGrantException.class,()->service.assignedTarget(owner,"task")).status());
        verify(tasks,times(4)).existsInOwnerScope("0","client","B","task");
        verifyNoMoreInteractions(tasks);
        verify(policies).candidates("0","client","B","",101);
        verifyNoMoreInteractions(policies);
        verifyNoInteractions(grants);
    }

    @Test void foreignTaskCannotEnumerateCandidatesAndResponseContainsNoRuntimeSecrets() {
        assertThrows(AgentTaskExecutionGrantException.class,()->service.candidates(owner,"foreign",null,50));
        verify(policies,never()).candidates(any(),any(),any(),any(),anyInt());
        assertEquals(Set.of("agentId","displayName","providerDisplayName","isMine","availability"),
                Arrays.stream(AgentTaskTargetSummaryDTO.class.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).collect(java.util.stream.Collectors.toSet()));
    }

    @Test void recommendationChecksAllPagesTogetherAfterLastCursorRead() {
        when(tasks.existsInOwnerScope("0","client","B","task")).thenReturn(true);
        var live=mock(TaskDeliberationRuntimeLookup.class);
        service.setDeliberationRuntime(live);
        var rows=java.util.stream.IntStream.rangeClosed(0,200).mapToObj(n->new AgentExternalServicePolicyDao.CandidateRow(
                "agent-%03d".formatted(n),n==100?"B":"external","Agent",n==99?null:n==100?"busy":"online")).toList();
        when(policies.candidates("0","client","B","",101)).thenReturn(rows.subList(0,101));
        when(policies.candidates("0","client","B","agent-099",101)).thenReturn(rows.subList(100,201));
        when(policies.candidates("0","client","B","agent-199",101)).thenReturn(List.of(rows.getLast()));
        var targets=new HashSet<TaskDeliberationRuntimeLookup.Scope>();
        for(var row:rows) if(row.status()!=null) targets.add(new TaskDeliberationRuntimeLookup.Scope(
                "0","client",row.ownerJiacn(),row.agentId()));
        when(live.readyScopes(targets)).thenReturn(Set.of(new TaskDeliberationRuntimeLookup.Scope("0","client","B","agent-100"),
                new TaskDeliberationRuntimeLookup.Scope("0","client","external","agent-200")));
        var result=service.recommendationCandidates(owner,"task");
        var order=inOrder(policies,live);
        for(String cursor:List.of("","agent-099","agent-199")) order.verify(policies).candidates("0","client","B",cursor,101);
        order.verify(live).readyScopes(targets);
        verifyNoMoreInteractions(live,policies);
        assertEquals(rows.stream().map(r->r.agentId()).toList(),result.stream().map(r->r.target().agentId()).toList());
        assertEquals("unavailable",result.getFirst().target().availability());
        assertEquals("unavailable",result.get(99).target().availability());
        assertTrue(result.get(100).target().isMine());
        assertEquals("busy",result.get(100).target().availability());
        assertFalse(result.getLast().target().isMine());
        assertEquals("online",result.getLast().target().availability());
    }

    @Test void recommendationDiscoveryUsesTaskAuthorityAndAllAuthorizedPages() throws Exception {
        assertThrows(AgentTaskExecutionGrantException.class,()->service.recommendationCandidates(owner,"foreign"));
        verify(policies,never()).candidates(any(),any(),any(),any(),anyInt());
        when(tasks.existsInOwnerScope("0","client","B","task")).thenReturn(true);
        var rows=java.util.stream.IntStream.range(0,101).mapToObj(n->new AgentExternalServicePolicyDao.CandidateRow(
                String.format("agent-%03d",n),"external-private-owner",String.format("agent-%03d",n),null)).toList();
        when(policies.candidates("0","client","B","",101)).thenReturn(rows);
        when(policies.candidates("0","client","B","agent-099",101)).thenReturn(List.of(rows.getLast()));
        var result=service.recommendationCandidates(owner,"task");
        verifyNoInteractions(runtimes); // no runtime SELECT per candidate on either page
        assertEquals(101,result.size());assertEquals("external-private-owner",result.getLast().skillProviderOwnerJiacn());
        assertFalse(result.getLast().target().isMine());assertTrue(result.getLast().abilities().isEmpty());
        String encoded=new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(result);
        assertFalse(encoded.contains("external-private-owner"));assertFalse(encoded.contains("skillProviderOwnerJiacn"));
        verify(policies,times(2)).candidates(eq("0"),eq("client"),eq("B"),anyString(),eq(101));
    }
}
