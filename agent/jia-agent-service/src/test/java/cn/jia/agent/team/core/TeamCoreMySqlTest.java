package cn.jia.agent.team.core;

import cn.jia.agent.config.TeamPlanSchemaInitializer;
import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.*;
import cn.jia.agent.service.funding.FundedBountyLegacyGuard;
import cn.jia.agent.service.impl.AgentLegacyTaskCompatibilityService;
import cn.jia.agent.service.impl.AgentTaskMutationTransactionImpl;
import cn.jia.agent.service.impl.team.close.TeamClose;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.Eligibility;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.agent.team.*;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.*;
import cn.jia.economy.task.TeamBilling;
import cn.jia.economy.task.TaskBillingException;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Private mysqld only. Real S row lock, DDL, repositories, codec, match, receipts and T1;
 * legacy writes and Economy use transactional test probes, not real wallets or provider calls. */
class TeamCoreMySqlTest extends SkillManagementMySqlFixture {
    private static final String HASH="a".repeat(64), PAYER="authenticated-user";
    private static final TeamScope S=new TeamScope("0","client","buyer","task");
    private static final String PREVIEW="preview-request-001", CONFIRM="confirm-request-001";
    private JdbcTemplate db;
    private final List<String> capabilityReads=Collections.synchronizedList(new ArrayList<>());
    private final AgentRuntimeDao profiles=mock(AgentRuntimeDao.class);
    private TeamTasks tasks;
    private TeamOperations operations;
    private TeamMandates mandates;
    private TeamStore store;
    private TeamBilling money;
    private TeamPolicy policy;
    private AgentExternalServicePolicyService external;
    private TeamAuthority access;
    private TeamDispatch dispatch;
    private final DispatchPorts.Native gateway=mock(DispatchPorts.Native.class);
    private final DispatchPorts.Close close=mock(DispatchPorts.Close.class);
    private final AgentTaskMetaDao meta=mock(AgentTaskMetaDao.class);
    private final AgentTaskExecutionGrantDao grants=mock(AgentTaskExecutionGrantDao.class);
    private final AgentTaskWorkItemDao work=mock(AgentTaskWorkItemDao.class);
    private final AgentTaskMemberDao members=mock(AgentTaskMemberDao.class);
    private final PersonalWorkspaceTaskLinkDao links=mock(PersonalWorkspaceTaskLinkDao.class);
    private final PersonalWorkspaceDao workspace=mock(PersonalWorkspaceDao.class);
    private TeamRecovery recovery;
    private final AtomicReference<AgentTaskExecutionGrantEntity> parent=new AtomicReference<>();
    private final AtomicBoolean detached=new AtomicBoolean();
    private final Set<String> offlineAgents=new HashSet<>();
    private final Set<String> unavailableSlots=new HashSet<>();
    private final Set<TeamBilling.Member> unpriced=new HashSet<>();
    private final Map<String,AgentTaskWorkItemEntity> items=new ConcurrentHashMap<>();
    private final Map<String,TeamState.Executor> rebindings=new HashMap<>();
    private final AtomicLong policyRevision=new AtomicLong(3);
    private final AtomicInteger memberLimit=new AtomicInteger(3);
    private final AtomicBoolean interrupt=new AtomicBoolean();
    private final List<String> locks=Collections.synchronizedList(new ArrayList<>());

    @BeforeEach void setup() throws Exception {
        String schema="team_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var source=source(schema);
        db=new JdbcTemplate(source) {
            @Override public <T> List<T> query(String sql,org.springframework.jdbc.core.RowMapper<T> mapper,Object... args) {
                if (sql.contains("FROM agent_team_capability ")) capabilityReads.add(sql);
                return super.query(sql,mapper,args);
            }
        };
        var initializer=new TeamPlanSchemaInitializer(db);
        initializer.afterPropertiesSet(); initializer.afterPropertiesSet();
        store=new TeamStore(db);
        db.execute("CREATE TABLE agent_task_meta(tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),task_id VARCHAR(100) PRIMARY KEY,"
                +"task_version BIGINT,reward_status VARCHAR(20),collaboration_mode VARCHAR(20),assigned_agent_id VARCHAR(100),coordinator_agent_id VARCHAR(100),max_agents INT,assigned_at BIGINT,update_time BIGINT)");
        db.update("INSERT INTO agent_task_meta VALUES ('0','client','buyer','task',7,'open','single',NULL,NULL,1,NULL,NULL)");
        db.execute("CREATE TABLE agent_task_execution_grant(tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),task_id VARCHAR(100) PRIMARY KEY,policy_revision VARCHAR(50))");
        db.execute("CREATE TABLE agent_runtime(tenant_id VARCHAR(50),client_id VARCHAR(50),owner_jiacn VARCHAR(50),"
                +"agent_id VARCHAR(100) PRIMARY KEY,binding_id BIGINT,name VARCHAR(100)) COLLATE utf8mb4_0900_ai_ci");
        for (String id:List.of("a","b","c")) addRuntime(id);
        db.execute("CREATE TABLE probe(kind VARCHAR(50),ref_id VARCHAR(100),PRIMARY KEY(kind,ref_id))");
        for (String id:List.of("a","b")) db.update("INSERT INTO agent_team_capability VALUES ('0','client',?,?,?,'campaign:1',?,'v1',?,1,1,1,10,0,?)",
                "owner-"+id,id,binding(id),id.equals("b")?"copy":"story",HASH,Long.MAX_VALUE);
        for (String id:List.of("a","b","c")) db.update("INSERT INTO agent_team_capability VALUES ('0','client',?,?,?,'campaign-trio:1',?,'v1',?,1,1,1,10,0,?)",
                "owner-"+id,id,binding(id),Map.of("a","story","b","copy","c","faq").get(id),HASH,Long.MAX_VALUE);
        when(meta.findByTaskIdForUpdateInOwnerScope(anyString(),anyString(),anyString(),anyString())).thenAnswer(invocation->{
            var rows=db.query("SELECT * FROM agent_task_meta WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=? FOR UPDATE",(rs,i)->{
                var root=new AgentTaskMetaEntity(); root.setTenantId("0"); root.setClientId("client");
                return root.setOwnerJiacn("buyer").setTaskId("task").setTaskVersion(rs.getLong("task_version")).setCurrentEventVersion(0L)
                        .setRiskLevel("low").setReviewRequired(false).setCollaborationMode(rs.getString("collaboration_mode"))
                        .setRewardStatus(rs.getString("reward_status")).setAssignedAgentId(rs.getString("assigned_agent_id"))
                        .setCoordinatorAgentId(rs.getString("coordinator_agent_id"));
            },invocation.getArguments());
            return rows.isEmpty()?null:rows.getFirst();
        });
        when(meta.updateStatusByVersionInOwnerScope(eq("0"),eq("client"),eq("buyer"),eq("task"),anyLong(),eq("running"),isNull(),isNull(),isNull()))
                .thenAnswer(call->db.update("UPDATE agent_task_meta SET reward_status='running',task_version=task_version+1 WHERE task_id=? AND task_version=?",
                        S.taskId(),call.<Long>getArgument(4)));
        var tx=new AgentTaskMutationTransactionImpl(meta,new DataSourceTransactionManager(source));
        var guards=mock(TaskAssigneeAuthorityService.class);
        when(guards.lockForAssignment(eq("0"),eq("client"),eq("buyer"),anyString())).thenAnswer(call->{
            String id=call.getArgument(3); locks.add(id);
            var e=executor(id);
            return new TaskAssigneeAuthorityService.Target("0","client",e.ownerJiacn(),id,e.bindingId(),policyRevision.get());
        });
        external=mock(AgentExternalServicePolicyService.class);
        when(external.candidateIds(eq(S.owner()),eq("task"),isNull(),anyInt())).thenReturn(new AgentExternalServicePolicyService.CandidateIds(
                List.of("a","b","c"),null));
        when(external.quoteTargets(eq(S.owner()),eq("task"),anyList(),anyBoolean())).thenAnswer(call->{
            List<String> ids=call.getArgument(2);
            return ids.stream().map(this::executor).map(e->new AgentExternalServicePolicyService.QuoteTarget(
                    e.agentId(),e.ownerJiacn(),e.bindingId(),policyRevision.get())).toList();
        });
        TaskDeliberationRuntimeLookup ready=scope->!offlineAgents.contains(scope.agentId());
        var identities=mock(AgentIdentityService.class);
        when(identities.lockActiveCanonicalAgentIdsInScope(eq("0"),eq("client"),anyString(),anyList()))
                .thenAnswer(call->detached.get()?List.of():call.getArgument(3));
        when(identities.requireActiveIdentityForBinding(eq("0"),eq("client"),anyString(),anyLong(),anyString())).thenAnswer(call->{
            String agent=call.getArgument(4);
            var e=executor(agent);
            var identity=new AgentIdentityRegistryEntity().setOwnerJiacn(e.ownerJiacn()).setCanonicalAgentId(agent)
                    .setBindingId(e.bindingId()).setLifecycleStatus("ACTIVE");
            identity.setTenantId("0"); identity.setClientId("client"); return identity;
        });
        policy=mock(TeamPolicy.class);
        when(policy.provider(TeamCandidates.Route.class)).thenReturn((scope,template,target)->!unavailableSlots.contains(target.slot()));
        var candidates=new TeamCandidates(external,guards,identities,mock(cn.jia.agent.hosting.HostingRentWorkAdmission.class),ready,profiles,store,policy);
        when(policy.newOrder(S)).thenAnswer(call->new TeamPolicy.Rules("r1","fee1",memberLimit.get(),2,50,2,600,List.of(2,3),List.of("campaign:1","campaign-trio:1"),true));
        var chat=mock(TeamPorts.Chat.class);
        when(chat.bind(eq(S),anyString(),eq(1L),anyString(),any())).thenAnswer(call->{
            db.update("INSERT INTO probe VALUES ('thread','one')"); return "owner-thread";
        });
        when(chat.answer(any(),eq("q1"),eq(HASH),anyMap())).thenAnswer(call->{
            db.update("INSERT INTO probe VALUES ('decision','one')"); return "decision-1";
        });
        when(policy.provider(TeamPorts.Chat.class)).thenReturn(chat);
        money=mock(TeamBilling.class); when(policy.billing()).thenReturn(money);
        org.mockito.stubbing.Answer<Set<TeamBilling.Member>> offers=call->{
            List<TeamBilling.Member> requested=call.getArgument(2);
            var available=new HashSet<>(requested); available.removeAll(unpriced); return available;
        };
        when(money.availableOffers(eq(S.billing()),anyString(),anyList())).thenAnswer(offers);
        when(money.selectableOffers(eq(S.billing()),anyString(),anyList())).thenAnswer(offers);
        when(money.quoteBest(eq(S.billing()),eq(PAYER),eq("campaign:1"),anyList(),anyLong(),anyLong())).thenAnswer(call->{
            if (call.<Long>getArgument(5)<160) return Optional.empty();
            var first=call.<List<TeamBilling.Proposal>>getArgument(3).getFirst();
            var members=first.members();
            return Optional.of(new TeamBilling.Quote("quote",first.planDigest(),"fee1",500,call.getArgument(4),List.of(
                    new TeamBilling.Line(members.getFirst(),"o1",101,5,96),new TeamBilling.Line(members.getLast(),"o2",59,2,57)),160,7,HASH));
        });
        when(money.quoteBest(eq(S.billing()),eq(PAYER),eq("campaign-trio:1"),anyList(),anyLong(),anyLong())).thenAnswer(call->{
            if (call.<Long>getArgument(5)<200) return Optional.empty();
            var first=call.<List<TeamBilling.Proposal>>getArgument(3).getFirst();
            var members=first.members();
            return Optional.of(new TeamBilling.Quote("trio",first.planDigest(),"fee1",500,call.getArgument(4),List.of(
                    new TeamBilling.Line(members.getFirst(),"copy",101,5,96),new TeamBilling.Line(members.get(1),"faq",40,2,38),
                    new TeamBilling.Line(members.getLast(),"story",59,2,57)),200,9,HASH));
        });
        when(money.hold(eq(S.billing()),eq(PAYER),eq("quote"),anyString())).thenAnswer(call->{
            db.update("INSERT INTO probe VALUES ('HELD','one')");
            if (interrupt.get()) throw new IllegalStateException("fault after reserve");
            return new TeamBilling.Receipt("reserve",1,HASH,160,TeamBilling.State.HELD,null);
        });
        var requirements=mock(AgentTaskRequirementSnapshotService.class);
        when(requirements.readCurrentWithinLockedTask(eq(S.owner()),eq("task"),any())).thenAnswer(call->new AgentTaskRequirementSnapshotService.CurrentSnapshot(
                "task",((AgentTaskMetaEntity)call.getArgument(2)).getTaskVersion(),1,"title","text",HASH,"CREATE"));
        when(requirements.freezeCurrent(S.owner(),"task",1)).thenReturn(new AgentTaskRequirementSnapshotService.Snapshot("0","client","buyer","task",1,"title","text",HASH,"CREATE"));
        var catalogue=mock(AgentTaskExecutionGrantService.class);
        when(catalogue.snapshotTaskInputsWithinLockedTask(S.owner(),"task")).thenReturn(new AgentTaskExecutionGrantService.InputCatalogue(HASH,
                List.of(new AgentTaskExecutionGrantService.AuthorizedInput("file",1,"INPUT","text/plain",7,HASH))));
        var file=new PersonalWorkspaceFileEntity().setFileId("file").setOwnerJiacn("buyer").setState("ACTIVE")
                .setSourceKind("UPLOAD").setOriginKind("USER_UPLOAD").setDisplayName("Brief");
        file.setTenantId("0"); file.setClientId("client");
        when(workspace.lockFile("0","client","buyer","file")).thenReturn(file);
        when(workspace.findFile("0","client","buyer","file")).thenReturn(file);
        var materials=new TeamMaterials(catalogue,requirements,workspace,links);
        when(grants.findByGrantForUpdate(eq("0"),eq("client"),eq("buyer"),eq("task"),anyString())).thenAnswer(call->parent.get());
        doAnswer(call->{
            AgentTaskExecutionGrantEntity grant=call.getArgument(0);
            assertEquals("[]",grant.getInputScopeJson()); assertEquals("[]",grant.getPermittedOperationsJson());
            assertEquals("owner-b",grant.getExecutorOwnerJiacn()); parent.set(grant);
            db.update("INSERT INTO agent_task_execution_grant VALUES ('0','client','buyer','task',?)",grant.getPolicyRevision()); return null;
        }).when(grants).insert(any());
        when(work.listByTaskForUpdate("0","client","buyer","task",501)).thenAnswer(call->List.copyOf(items.values()));
        when(work.findByTaskAndWorkItemId(eq("0"),eq("client"),eq("buyer"),eq("task"),anyString())).thenAnswer(call->items.get((String)call.getArgument(4)));
        when(work.insert(eq("0"),eq("client"),eq("buyer"),any())).thenAnswer(call->{
            AgentTaskWorkItemDTO item=call.getArgument(3);
            assertEquals(TeamState.WORK_TYPE,item.getWorkType()); assertEquals("pending",item.getStatus());
            var row=new AgentTaskWorkItemEntity().setOwnerJiacn("buyer").setTaskId("task").setStatus(item.getStatus())
                    .setWorkItemId(item.getWorkItemId()).setAssigneeAgentId(item.getAssigneeAgentId()).setWorkType(item.getWorkType())
                    .setDependencyJson(item.getDependencyJson()).setRequiredItem(item.getRequiredItem()).setVersion(1L)
                    .setAttemptCount(item.getAttemptCount()).setMaxAttempts(item.getMaxAttempts());
            row.setTenantId("0"); row.setClientId("client"); items.put(item.getWorkItemId(),row);
            return db.update("INSERT INTO probe VALUES ('work',?)",item.getWorkItemId());
        });
        var plans=new TeamPlans(policy,store);
        access=new TeamAuthority(tx,store,plans,candidates,policy,materials,grants,work,members);
        dispatch=new TeamDispatch(access,policy,store,new DispatchStore(db),new DispatchWork(work,meta),candidates,materials,
                new DefaultListableBeanFactory().getBeanProvider(TeamDispatchJob.class));
        var signing=new TeamSigning(store,policy,materials,candidates,grants,members,work,mock(AgentLegacyTaskCompatibilityService.class),mock(FundedBountyLegacyGuard.class));
        operations=new TeamOperations(access,store,materials,candidates);
        mandates=new TeamMandates(store,policy,materials,candidates,access,operations,plans,signing);
        recovery=new TeamRecovery(store,access,mandates,policy);
        tasks=new TeamTasks(access,store,policy,materials,operations,new TeamPreviews(policy,candidates,materials,plans,signing),mandates,work);
    }
    private TeamState.Executor executor(String id) {
        return rebindings.getOrDefault(id,new TeamState.Executor("0","client","owner-"+id,id,binding(id)));
    }
    private void addRuntime(String id) {
        db.update("INSERT INTO agent_runtime VALUES ('0','client',?,?,?,?)","owner-"+id,id,binding(id),"Name-"+id);
    }
    private static long binding(String id) {
        return id.startsWith("story-")?10+Long.parseLong(id.substring(6)):id.equals("a")?1:id.equals("b")?2:3;
    }
    private static Map<String,Object> preview() {
        return Map.of("taskVersion","7","requirementRevision","1","goals",List.of("shots","social"),"mode","MANUAL",
                "preferences",List.of(Map.of("slot","copy","agentId","b"),Map.of("slot","story","agentId","a")),
                "sources",List.of(Map.of("slot","brief","fileId","file","version","1","sha256",HASH)),
                "replacementPolicy",Map.of("enabled",false,"alternates",List.of(),"lockedSlots",List.of("copy"),"maxChanges",0,"expiresAtMs","0"));
    }
    private Map<String,Object> confirmBody() {
        return confirmBody(tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",preview()));
    }
    private Map<String,Object> confirmBody(Map<String,Object> view) {
        assertEquals(true,view.get("available")); assertEquals("160",view.get("totalWen"));
        var body=new HashMap<>(view);
        body.keySet().retainAll(Set.of("taskVersion","requirementRevision","planId","planDigest","quoteId","assignments"));
        return body;
    }
    private Map<String,Object> authorize(long limit) { return authorize(limit,List.of("a")); }
    private Map<String,Object> authorize(long limit,List<String> stories) { return authorize(limit,stories,600000); }
    private Map<String,Object> authorize(long limit,List<String> stories,long durationMs) {
        var m=new HashMap<>(preview()); m.remove("preferences"); m.remove("mode");
        m.put("templateIds",List.of("campaign:1")); m.put("maxTotalWen",String.valueOf(limit)); m.put("leadId","b");
        m.put("feeRevision","fee1"); m.put("maxMembers",2); m.put("expiresAtMs",String.valueOf(System.currentTimeMillis()+durationMs));
        var allowed=new ArrayList<Map<String,String>>();
        allowed.add(Map.of("template","campaign:1","slot","copy","agentId","b"));
        for (var id:stories) allowed.add(Map.of("template","campaign:1","slot","story","agentId",id));
        m.put("allowedCandidates",allowed);
        var preview=tasks.post(S,PAYER,"MANDATE_PREVIEW","mandate-preview-"+limit,"",m);
        m.put("scopeDigest",preview.get("scopeDigest"));
        return tasks.post(S,PAYER,"MANDATE","mandate-consent-"+limit,"",m);
    }
    private String authorizeRankedStories() {
        db.update("INSERT INTO agent_team_capability VALUES ('0','client','owner-c','c',?,'campaign:1','story','v1',?,1,1,1,5,0,?)",
                binding("c"),HASH,Long.MAX_VALUE);
        return (String)authorize(160,List.of("a","c")).get("mandateId");
    }
    private int count(String kind) { return db.queryForObject("SELECT COUNT(*) FROM probe WHERE kind=?",Integer.class,kind); }
    @Test void recommendationReadsNextAuthorizedPageOnlyWithinBudgetAndDoesNotPageForManual() {
        var first=new ArrayList<String>();
        for(int i=0;i<50;i++) first.add("0"+i);
        var next=new AgentExternalServicePolicyService.CandidateIds(List.of("a","b"),null);
        when(external.candidateIds(S.owner(),"task",null,50)).thenReturn(new AgentExternalServicePolicyService.CandidateIds(first,"049"));
        when(external.candidateIds(S.owner(),"task","049",2)).thenReturn(next);
        var request=new HashMap<>(preview()); request.remove("preferences"); request.put("mode","RECOMMENDED");
        var limited=tasks.post(S,PAYER,"PREVIEW","limited-preview-01","",request);
        assertEquals(List.of("TEAM_LIMIT"),limited.get("reasons"));
        verify(external,never()).candidateIds(eq(S.owner()),eq("task"),eq("049"),anyInt());
        when(policy.newOrder(S)).thenReturn(new TeamPolicy.Rules("r1","fee1",2,2,52,2,600,List.of(2),List.of("campaign:1"),true));
        var found=tasks.post(S,PAYER,"PREVIEW","paged-preview-0001","",request);
        assertEquals("160",found.get("totalWen"));
        assertEquals(preview().get("preferences"),found.get("assignments"));
        verify(external).candidateIds(S.owner(),"task","049",2);
        clearInvocations(external);
        confirmBody();
        verify(external,never()).candidateIds(any(),anyString(),any(),anyInt());
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
    }
    @Test void manualTeamNamesComeOnlyFromEachExecutorsBoundDisplay() {
        when(profiles.findBoundDisplay("0","client","owner-a","a",1L))
                .thenReturn(new AgentRuntimeDao.BoundDisplay("Name-a","online"));
        var result=tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",preview());
        assertEquals(true,result.get("available"));
        assertEquals(List.of("Name-a","b"),((List<?>)result.get("candidates")).stream()
                .map(row->(String)((Map<?,?>)row).get("name")).sorted().toList());
        verify(profiles,atLeastOnce()).findBoundDisplay("0","client","owner-b","b",2L);
        verify(profiles,never()).findByAgentId(anyString());
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
    }
    @Test void offerReadLosesOneProviderBeforeTeamRankingAndManualReplay() {
        db.update("INSERT INTO agent_team_capability VALUES ('0','client','owner-c','c',?,'campaign:1','story','v1',?,1,1,1,5,0,?)",
                binding("c"),HASH,Long.MAX_VALUE);
        var original=confirmBody();
        when(money.previewAvailable(any(),anyString(),anyString(),anyString())).thenReturn(true);
        assertEquals(original,confirmBody(operations.lookup(S,PAYER,"PREVIEW",PREVIEW)));
        clearInvocations(money);
        doAnswer(call->{
            var members=call.<List<TeamBilling.Member>>getArgument(2);
            assertTrue(members.stream().anyMatch(m->m.agentId().equals("a")));
            offlineAgents.add("a");
            return Set.copyOf(members);
        }).when(money).availableOffers(eq(S.billing()),eq("campaign:1"),anyList());
        var manual=tasks.post(S,PAYER,"PREVIEW","lost-during-offers-01","",preview());
        assertEquals(List.of("NOT_ELIGIBLE"),manual.get("reasons"));
        assertFalse(manual.containsKey("quoteId"));
        offlineAgents.clear();
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->operations.lookup(S,PAYER,"PREVIEW",PREVIEW)).code());
        offlineAgents.clear();
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",preview())).code());
        verify(money,never()).previewAvailable(any(),anyString(),anyString(),anyString());
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",original)).code());
        verify(money,never()).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        offlineAgents.clear();
        var auto=new HashMap<>(preview());auto.remove("preferences");auto.put("mode","RECOMMENDED");
        var result=tasks.post(S,PAYER,"PREVIEW","lost-during-offers-02","",auto);
        assertEquals(List.of(Map.of("slot","copy","agentId","b"),Map.of("slot","story","agentId","c")),result.get("assignments"));
        assertEquals(2,((List<?>)result.get("candidates")).size());
        verify(money).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals(0,count("HELD"));assertEquals(0,count("work"));
    }
    @Test void discoveryBatchesOnlineCandidatesButSigningLocksFreshCapabilities() {
        var page=new ArrayList<String>();
        for (int i=0;i<128;i++) page.add("0"+i);
        for (String id:List.of("a","b")) page.add(id);
        when(external.candidateIds(S.owner(),"task",null,50)).thenReturn(new AgentExternalServicePolicyService.CandidateIds(page.subList(0,50),"049"));
        when(external.candidateIds(S.owner(),"task","049",50)).thenReturn(new AgentExternalServicePolicyService.CandidateIds(page.subList(50,100),"099"));
        when(external.candidateIds(S.owner(),"task","099",30)).thenReturn(new AgentExternalServicePolicyService.CandidateIds(page.subList(100,130),null));
        when(policy.newOrder(S)).thenReturn(new TeamPolicy.Rules("r1","fee1",2,2,130,2,600,List.of(2),List.of("campaign:1"),true));
        var request=new HashMap<>(preview()); request.remove("preferences"); request.put("mode","RECOMMENDED");
        offlineAgents.addAll(List.of("a","b"));
        var empty=tasks.post(S,PAYER,"PREVIEW","empty-discovery-01","",request);
        assertEquals(List.of("NOT_ELIGIBLE"),empty.get("reasons"));
        assertEquals(1,capabilityReads.size()); verifyNoInteractions(profiles);
        offlineAgents.clear(); capabilityReads.clear();
        var result=tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",request);
        assertEquals(preview().get("preferences"),result.get("assignments")); assertEquals("160",result.get("totalWen"));
        assertEquals(2,capabilityReads.size()); assertTrue(capabilityReads.stream().noneMatch(sql->sql.contains("FOR SHARE")));
        verifyNoInteractions(profiles);
        assertEquals(List.of("Name-a","Name-b"),((List<?>)result.get("candidates")).stream()
                .map(row->(String)((Map<?,?>)row).get("name")).sorted().toList());
        capabilityReads.clear();
        db.update("UPDATE agent_team_capability SET enabled=0 WHERE agent_id='a' AND template_id='campaign:1'");
        var command=new HashMap<>(result);
        command.keySet().retainAll(Set.of("taskVersion","requirementRevision","planId","planDigest","quoteId","assignments"));
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",command)).code());
        assertFalse(capabilityReads.isEmpty()); assertTrue(capabilityReads.stream().allMatch(sql->sql.endsWith("FOR SHARE")));
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
    }
    @Test void discoveryBatchesMatchExactIdentitySlotAndValidity() {
        var a=new TeamState.Executor("0","client","owner-a","a",1);
        var b=new TeamState.Executor("0","client","owner-b","b",2);
        var actors=List.of(a,b); var slots=List.of("copy","story");
        // All values in the mixed tuple occur in the request, but never as this identity.
        for (var e:List.of(new TeamState.Executor("0","client","owner-b","a",2),
                new TeamState.Executor("1","client","owner-a","a",1),new TeamState.Executor("0","Client","owner-b","b",2),
                new TeamState.Executor("0","client","owner-a","a",2))) {
            db.update("INSERT INTO agent_team_capability VALUES (?,?,?,?,?,'campaign:1','copy','v1',?,1,1,1,99,0,?)",
                    e.tenantId(),e.clientId(),e.ownerJiacn(),e.agentId(),e.bindingId(),HASH,Long.MAX_VALUE);
        }
        db.update("INSERT INTO agent_team_capability VALUES ('0','client','owner-a','a',1,'campaign:1','faq','v1',?,1,1,1,99,0,?)",HASH,Long.MAX_VALUE);
        long now=System.currentTimeMillis();
        var expected=Map.of(a,Map.of("story",new TeamStore.Discovered(store.capability(a,"campaign:1","story",now,false),"Name-a",Long.MAX_VALUE)),
                b,Map.of("copy",new TeamStore.Discovered(store.capability(b,"campaign:1","copy",now,false),"Name-b",Long.MAX_VALUE)));
        assertEquals(expected,store.discoverCapabilities(actors,"campaign:1",slots,now));
        for (String mismatch:List.of("tenant_id='1'","client_id='Client'","owner_jiacn='OWNER-a'","agent_id='A'","binding_id=2")) {
            assertEquals(1,db.update("UPDATE agent_runtime SET "+mismatch+" WHERE agent_id='a'"));
            assertEquals(Map.of(b,expected.get(b)),store.discoverCapabilities(actors,"campaign:1",slots,now),mismatch);
            assertEquals(1,db.update("DELETE FROM agent_runtime WHERE agent_id='a'"));
            addRuntime("a");
        }
        db.update("DELETE FROM agent_runtime WHERE agent_id='a'");
        assertEquals(Map.of(b,expected.get(b)),store.discoverCapabilities(actors,"campaign:1",slots,now));
        addRuntime("a");
        db.update("UPDATE agent_team_capability SET expires_at=? WHERE agent_id='a'",now);
        db.update("UPDATE agent_team_capability SET isolated=0 WHERE agent_id='b'");
        assertTrue(store.discoverCapabilities(actors,"campaign:1",slots,now).isEmpty());
        db.update("UPDATE agent_team_capability SET isolated=1,enabled=0 WHERE agent_id='b'");
        assertTrue(store.discoverCapabilities(actors,"campaign:1",slots,now).isEmpty());
        capabilityReads.clear();
        assertTrue(store.discoverCapabilities(List.of(),"campaign:1",slots,now).isEmpty()); assertTrue(capabilityReads.isEmpty());
    }
    @Test void shortlistFiltersOfflineAndUnpricedBeforeRankingAndKeepsOutOfBandPreference() {
        var page=new ArrayList<String>();
        for (String id:List.of("a","b")) page.add(id);
        for (int i=0;i<10;i++) {
            String id="story-"+i; addRuntime(id);
            page.add(id);
            db.update("INSERT INTO agent_team_capability VALUES ('0','client',?,?,?,'campaign:1','story','v1',?,1,1,1,?,0,?)",
                    "owner-"+id,id,binding(id),HASH,20+i,Long.MAX_VALUE);
        }
        offlineAgents.add("story-9");
        unpriced.add(new TeamBilling.Member("story","story-8","owner-story-8",binding("story-8")));
        when(external.candidateIds(S.owner(),"task",null,50)).thenReturn(new AgentExternalServicePolicyService.CandidateIds(page,null));
        var request=new HashMap<>(preview()); request.remove("preferences"); request.put("mode","RECOMMENDED");
        var ranked=tasks.post(S,PAYER,"PREVIEW","ranked-preview-001","",request);
        assertEquals(List.of(Map.of("slot","copy","agentId","b"),Map.of("slot","story","agentId","story-7")),ranked.get("assignments"));
        assertEquals(9,((List<?>)ranked.get("candidates")).size());
        request.put("preferences",List.of(Map.of("slot","story","agentId","a")));
        var pinned=tasks.post(S,PAYER,"PREVIEW","pinned-preview-001","",request);
        assertEquals(preview().get("preferences"),pinned.get("assignments"));
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
    }
    @Test void denseRecommendationPricesBothBestTeamsAndNeverQuotesAPartialTie() {
        var page=new ArrayList<String>();
        for (int i=0;i<8;i++) {
            String id="story-"+i; addRuntime(id);
            page.add(id);
            for (String slot:List.of("copy","story"))
                db.update("INSERT INTO agent_team_capability VALUES ('0','client',?,?,?,'campaign:1',?,'v1',?,1,1,1,?,0,?)",
                        "owner-"+id,id,binding(id),slot,HASH,30-i,Long.MAX_VALUE);
        }
        when(external.candidateIds(S.owner(),"task",null,50)).thenReturn(new AgentExternalServicePolicyService.CandidateIds(page,null));
        // The second equally qualified combination is cheaper; a first-hit shortcut would overquote.
        doAnswer(call->{
            List<TeamBilling.Proposal> band=call.getArgument(3);
            assertEquals(List.of("story-0","story-1"),band.stream().map(p->p.members().getFirst().agentId()).toList());
            var winner=band.getLast();
            return Optional.of(new TeamBilling.Quote("quote",winner.planDigest(),"fee1",500,call.getArgument(4),List.of(
                    new TeamBilling.Line(winner.members().getFirst(),"o1",91,4,87),
                    new TeamBilling.Line(winner.members().getLast(),"o2",59,2,57)),150,6,HASH));
        }).when(money).quoteBest(eq(S.billing()),eq(PAYER),eq("campaign:1"),anyList(),anyLong(),anyLong());
        var request=new HashMap<>(preview()); request.remove("preferences"); request.put("mode","RECOMMENDED");
        var result=tasks.post(S,PAYER,"PREVIEW","dense-preview-0001","",request);
        assertEquals("150",result.get("totalWen"));
        assertEquals(List.of(Map.of("slot","copy","agentId","story-1"),Map.of("slot","story","agentId","story-0")),result.get("assignments"));
        assertEquals(8,((List<?>)result.get("candidates")).size());
        verify(money).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        clearInvocations(money);
        db.update("UPDATE agent_team_capability SET quality_score=30 WHERE tenant_id='0' AND client_id='client' AND template_id='campaign:1'");
        // The 72 search edges fit; the complete 56-way tie exceeds the independent pricing budget.
        when(policy.newOrder(S)).thenReturn(new TeamPolicy.Rules("r1","fee1",3,2,80,2,600,List.of(2,3),List.of("campaign:1"),true));
        var tied=tasks.post(S,PAYER,"PREVIEW","dense-preview-0002","",request);
        assertEquals(List.of("TEAM_LIMIT"),tied.get("reasons"));
        verify(money,never()).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
    }
    @Test void faqCannotBeDroppedOrUpsoldWhenLiveCapacityChanges() {
        var options=tasks.options(S,PAYER);
        assertEquals(false,options.get("activePlan")); assertEquals("fee1",options.get("feeRevision"));
        assertEquals(1,((List<?>)options.get("files")).size());
        var request=new HashMap<>(preview()); request.remove("preferences"); request.put("mode","RECOMMENDED");
        var two=tasks.post(S,PAYER,"PREVIEW","recommended-0001","",request);
        assertEquals("160",two.get("totalWen"));
        request.put("goals",List.of("social","shots","faq")); memberLimit.set(2);
        var refused=tasks.post(S,PAYER,"PREVIEW","recommended-0002","",request);
        assertEquals(false,refused.get("available")); assertFalse(refused.containsKey("plan"));
        memberLimit.set(3);
        var three=tasks.post(S,PAYER,"PREVIEW","recommended-0003","",request);
        assertEquals("200",three.get("totalWen"));
        var plan=TeamJson.read(TeamJson.canonical(three.get("plan")),TeamPlan.class);
        assertEquals("campaign-trio:1",plan.template()); assertEquals(3,plan.participants().size()); assertEquals(2,plan.parallelism());
        request.put("preferences",List.of(Map.of("slot","copy","agentId","a")));
        assertEquals(false,tasks.post(S,PAYER,"PREVIEW","recommended-0004","",request).get("available"));
        assertEquals(0,count("work")); assertEquals(0,count("HELD"));
    }
    private void withdrawDuringHold(Runnable withdraw) {
        doAnswer(call->{
            db.update("INSERT INTO probe VALUES ('HELD','one')");
            withdraw.run();
            return new TeamBilling.Receipt("reserve",1,HASH,160,TeamBilling.State.HELD,null);
        }).when(money).hold(eq(S.billing()),eq(PAYER),eq("quote"),anyString());
    }
    private void assertSigningRolledBack() {
        assertEquals(0,count("work")); assertEquals(0,count("HELD"));
        assertNull(store.run(S)); assertFalse(store.marked(S));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_team_intent",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_task_execution_grant",Integer.class));
        assertEquals("open",db.queryForObject("SELECT reward_status FROM agent_task_meta",String.class));
    }
    @Test void directConfirmationLosingDiscussionDuringHoldRollsBackButCommittedReplayStaysReadable() {
        var manual=confirmBody();
        var request=new HashMap<>(preview());request.remove("preferences");request.put("mode","RECOMMENDED");
        var recommended=confirmBody(tasks.post(S,PAYER,"PREVIEW","auto-before-hold-01","",request));
        var drop=new AtomicBoolean(true);
        withdrawDuringHold(()->{ if (drop.get()) offlineAgents.add("b"); });
        for (var body:List.of(manual,recommended)) {
            offlineAgents.clear();
            assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",body)).code());
            assertTrue(offlineAgents.contains("b")); assertSigningRolledBack();
            assertNull(store.operation(S,PAYER,"CONFIRM",CONFIRM));
        }
        drop.set(false); offlineAgents.clear();
        var result=tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",recommended);
        offlineAgents.addAll(List.of("a","b"));
        assertEquals(result,tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",recommended));
        assertEquals(result,operations.lookup(S,PAYER,"CONFIRM",CONFIRM));
        verify(money,times(3)).hold(any(),anyString(),anyString(),anyString());
        assertEquals(1,count("HELD")); assertEquals(3,count("work"));
    }
    @Test void delegatedTemplateLossDuringHoldPreservesMandateAndShortRetry() {
        var id=(String)authorize(160).get("mandateId"); var before=store.mandate(S,id);
        withdrawDuringHold(()->unavailableSlots.add("story"));
        var hint=nextRecruit();
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->recovery.process(hint)).code());
        assertTrue(unavailableSlots.contains("story")); assertSigningRolledBack();
        assertEquals(before,store.mandate(S,id)); assertTrue(recruitAt()>hint.at() && recruitAt()<before.expiresAt());
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(hint));
        verify(money).hold(any(),anyString(),anyString(),anyString());
    }
    @Test void interruptedHoldRollsBackThenSameKeyCommitsOnce() {
        var command=confirmBody(); assertEquals(0,count("HELD"));
        interrupt.set(true);
        assertThrows(IllegalStateException.class,()->tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",command));
        assertEquals(0,count("work")); assertEquals(0,count("HELD")); assertFalse(store.marked(S));
        assertEquals(List.of("a","b"),locks);
        interrupt.set(false);
        var ok=tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",command);
        assertEquals(ok,tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",command));
        assertEquals(ok,operations.lookup(S,PAYER,"CONFIRM",CONFIRM));
        assertEquals(3,count("work")); assertEquals(1,count("HELD")); assertTrue(store.marked(S));
        command.put("quoteId","different");
        assertEquals("KEY_REUSED",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",command)).code());
        assertThrows(TeamFailure.class,()->operations.lookup(new TeamScope("0","other","buyer","task"),PAYER,"CONFIRM",CONFIRM));
        assertThrows(TeamFailure.class,()->operations.lookup(new TeamScope("0","client","owner-b","task"),PAYER,"CONFIRM",CONFIRM));
        access.locked(S,(root,c)->{
            assertEquals("b",root.getAssignedAgentId()); assertFalse(c.run().initialized()); assertEquals(3,c.refs().size());
            var next=c.run().controls(true,false,false,"INITIALIZING",1);
            store.advance(S,1,next); assertEquals(next,store.run(S)); return true;
        });
    }
    @Test void missingCurrentOfferFiltersDiscoveryButCannotRepriceAnExistingQuote() {
        var command=confirmBody();
        unpriced.add(new TeamBilling.Member("copy","b","owner-b",binding("b")));
        var refused=tasks.post(S,PAYER,"PREVIEW","preview-no-offer-001","",preview());
        assertEquals(false,refused.get("available")); assertEquals(List.of("NOT_ELIGIBLE"),refused.get("reasons"));
        assertEquals(0,count("HELD"));
        tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",command);
        assertEquals(1,count("HELD"));
    }
    @Test void previewReplayAndLookupUseOriginalQuoteEvenWhenCurrentSupplyIsAvailableAgain() {
        var original=tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",preview());
        String digest=(String)original.get("planDigest");
        // A price change preserves the quote; withdrawal followed by reopening does not.
        when(money.previewAvailable(S.billing(),PAYER,"quote",digest)).thenReturn(true,true,false);
        assertEquals(original,operations.lookup(S,PAYER,"PREVIEW",PREVIEW));
        assertEquals(original,tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",preview()));
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->operations.lookup(S,PAYER,"PREVIEW",PREVIEW)).code());
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",preview())).code());
        verify(money,times(4)).previewAvailable(S.billing(),PAYER,"quote",digest);
        verify(money).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals(0,count("HELD"));
    }
    @Test void mandatePreviewWithoutBothVersionProofsRequiresAFreshPreview() {
        var consent=authorize(160);
        var original=store.operation(S,PAYER,"MANDATE_PREVIEW","mandate-preview-160");
        var body=TeamJson.object(store.mandate(S,(String)consent.get("mandateId")).request());
        for(String field:List.of("taskVersion","requirementRevision")) {
            String key="old-mandate-preview-"+field;
            operations.post(S,PAYER,"MANDATE_PREVIEW",key,body,(root,op)->{
                var preview=mandates.preview(S,PAYER,root,body);
                var guard=new HashMap<>(preview.guard()); guard.remove(field);
                return new TeamOperations.Result(preview.data(),guard);
            });
            assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->operations.lookup(S,PAYER,"MANDATE_PREVIEW",key)).code());
        }
        assertEquals(TeamJson.object(original.response()),operations.lookup(S,PAYER,"MANDATE_PREVIEW","mandate-preview-160"));
        assertEquals(consent.get("mandateId"),tasks.options(S,PAYER).get("activeMandateId"));
        assertEquals(0,count("HELD"));
    }
    @Test void unquotedAndSignedReceiptsDoNotRequireAPreviewQuote() {
        unavailableSlots.add("story");
        var refused=tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",preview());
        assertEquals(false,refused.get("available"));
        assertEquals(refused,operations.lookup(S,PAYER,"PREVIEW",PREVIEW));
        unavailableSlots.clear();
        var id=(String)authorize(160).get("mandateId");
        assertNotNull(operations.lookup(S,PAYER,"MANDATE_PREVIEW","mandate-preview-160").get("scopeDigest"));
        operations.post(S,PAYER,"SWAP_PREVIEW","swap-preview-0001",Map.of(),(root,op)->{
            var receipt=store.operation(S,PAYER,"MANDATE_PREVIEW","mandate-preview-160");
            return new TeamOperations.Result(Map.of("changeId","change"),TeamJson.object(receipt.guard()));
        });
        // Legacy preview without expiry or parent proof cannot be presented as current.
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->operations.lookup(S,PAYER,"SWAP_PREVIEW","swap-preview-0001")).code());
        var signed=mandates.recruit(S,id,1);
        assertEquals(signed,mandates.recruit(S,id,1));
        verify(money,never()).previewAvailable(any(),any(),any(),any());
    }
    @Test void deliberationReadyDoesNotBypassTeamRouteAtPreviewOrSigning() {
        var command=confirmBody();
        unavailableSlots.add("story");
        var refused=tasks.post(S,PAYER,"PREVIEW","preview-no-route-001","",preview());
        assertEquals(false,refused.get("available")); assertEquals(List.of("NOT_ELIGIBLE"),refused.get("reasons"));
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",command)).code());
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
    }
    @Test void sameOwnerNewBindingRejectsManualPreviewAtEqualPrice() {
        rejectReboundPreview(preview(),"owner-a");
    }
    @Test void differentOwnerNewBindingRejectsRecommendedPreviewAtEqualPrice() {
        var request=new HashMap<>(preview()); request.remove("preferences"); request.put("mode","RECOMMENDED");
        rejectReboundPreview(request,"next-owner");
    }
    private void rejectReboundPreview(Map<String,Object> request,String owner) {
        var old=confirmBody(tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",request));
        // Keep both capabilities, policy revision, route and price valid. Only the synthetic
        // identity port and runtime projection move; an unavailable offer must not mask a stale binding.
        var next=new TeamState.Executor("0","client",owner,"a",99);
        rebindings.put("a",next);
        assertEquals(1,db.update("UPDATE agent_runtime SET owner_jiacn=?,binding_id=? WHERE agent_id='a'",owner,next.bindingId()));
        db.update("INSERT INTO agent_team_capability VALUES ('0','client',?,'a',?,'campaign:1','story','v1',?,1,1,1,10,0,?)",
                owner,next.bindingId(),HASH,Long.MAX_VALUE);
        when(money.previewAvailable(any(),anyString(),anyString(),anyString())).thenReturn(true);
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->operations.lookup(S,PAYER,"PREVIEW",PREVIEW)).code());
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"PREVIEW",PREVIEW,"",request)).code());
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",old)).code());
        verify(money,never()).previewAvailable(any(),any(),any(),any());
        verify(money,never()).hold(any(),any(),any(),any());
        assertNull(parent.get()); assertEquals(0,count("work")); assertEquals(0,count("HELD"));

        var fresh=confirmBody(tasks.post(S,PAYER,"PREVIEW","new-binding-preview","",request));
        assertEquals(old.get("assignments"),fresh.get("assignments"));
        assertNotEquals(old.get("planDigest"),fresh.get("planDigest"));
        var signed=tasks.post(S,PAYER,"CONFIRM","new-binding-confirm","",fresh);
        assertEquals(signed,tasks.post(S,PAYER,"CONFIRM","new-binding-confirm","",fresh));
        assertEquals(next,access.locked(S,(root,c)->c.frozen().target("story").executor()));
        verify(money).hold(S.billing(),PAYER,"quote",(String)fresh.get("planDigest"));
        assertEquals(1,count("HELD")); assertEquals(3,count("work"));
    }
    @Test void switchReopenedDoesNotRestorePreviewOrVisibleReceipt() {
        var command=confirmBody(); policyRevision.addAndGet(2);
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",command)).code());
        assertThrows(TeamFailure.class,()->operations.lookup(S,PAYER,"PREVIEW",PREVIEW));
        verify(money,never()).previewAvailable(any(),any(),any(),any());
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
    }
    @Test void withdrawnTopOfferCannotBePinnedButAutoCanChooseAuthorizedLowerRank() {
        var id=authorizeRankedStories();
        var copy=new TeamBilling.Member("copy","b","owner-b",binding("b"));
        var top=new TeamBilling.Member("story","a","owner-a",binding("a"));
        var backup=new TeamBilling.Member("story","c","owner-c",binding("c"));
        unpriced.add(top);
        var lead=new TeamState.Executor("0","client","owner-b","b",binding("b"));
        var pinned=new TeamPorts.Recruitment.Proposal(id,1,"campaign:1",Map.of("copy","b","story","a"));
        assertEquals("NOT_ELIGIBLE",assertThrows(TeamFailure.class,()->mandates.propose(S,lead,pinned)).code());
        verify(money,never()).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals("ACTIVE",tasks.mandate(S,PAYER,id).get("status"));
        mandates.recruit(S,id,1);
        verify(money,times(2)).selectableOffers(S.billing(),"campaign:1",List.of(copy,top,backup));
        verify(money).quoteBest(eq(S.billing()),eq(PAYER),eq("campaign:1"),
                argThat(band->band.size()==1 && band.getFirst().members().equals(List.of(copy,backup))),anyLong(),eq(160L));
        verify(money).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals(1,count("HELD"));
    }
    @Test void selectableOffersCannotAddAgentsOrSubstituteAnotherBinding() {
        var id=(String)authorize(160).get("mandateId");
        doReturn(Set.of(new TeamBilling.Member("copy","b","owner-b",binding("b")),
                new TeamBilling.Member("story","a","owner-a",99),new TeamBilling.Member("story","c","owner-c",binding("c"))))
                .when(money).selectableOffers(eq(S.billing()),eq("campaign:1"),anyList());
        assertEquals("NOT_ELIGIBLE",assertThrows(TeamFailure.class,()->mandates.recruit(S,id,1)).code());
        verify(money,never()).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals("ACTIVE",tasks.mandate(S,PAYER,id).get("status"));
    }
    @Test void changedAuthorizationCannotProbeOffersOrQuote() {
        var id=authorizeRankedStories();
        policyRevision.incrementAndGet();
        assertEquals("MANDATE_STALE",assertThrows(TeamFailure.class,()->mandates.recruit(S,id,1)).code());
        verify(money,never()).selectableOffers(any(),anyString(),anyList());
        verify(money,never()).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
    }
    @Test void onlyOverBudgetCanAdvanceToTheNextAuthorizedBand() {
        var id=authorizeRankedStories();
        doReturn(Optional.empty()).when(money).quoteBest(eq(S.billing()),eq(PAYER),eq("campaign:1"),
                argThat(band->band.size()==1 && band.getFirst().members().getLast().agentId().equals("a")),anyLong(),eq(160L));
        var signed=mandates.recruit(S,id,1);
        assertEquals(signed,mandates.recruit(S,id,1));
        verify(money,times(2)).quoteBest(eq(S.billing()),eq(PAYER),eq("campaign:1"),anyList(),anyLong(),eq(160L));
        verify(money).quoteBest(eq(S.billing()),eq(PAYER),eq("campaign:1"),
                argThat(band->band.size()==1 && band.getFirst().members().getLast().agentId().equals("c")),anyLong(),eq(160L));
        assertEquals(1,count("HELD"));
    }
    @Test void failedFormalQuoteRollsBackWithoutTryingAnotherAuthorizedCandidate() {
        var id=authorizeRankedStories();
        var failure=new TaskBillingException(TaskBillingException.Reason.QUOTE_BINDING_CHANGED);
        doAnswer(call->{
            db.update("INSERT INTO probe VALUES ('QUOTE','one')");
            throw failure;
        }).when(money).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertSame(failure,assertThrows(TaskBillingException.class,()->mandates.recruit(S,id,1)));
        verify(money).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals("ACTIVE",tasks.mandate(S,PAYER,id).get("status"));
        assertEquals(0,count("QUOTE")); assertEquals(0,count("HELD"));
    }
    @Test void oneWenOverAndRevokedMandateNeverCharge() {
        String first=(String)authorize(159).get("mandateId");
        assertEquals("BUDGET_EXCEEDED",assertThrows(TeamFailure.class,()->mandates.recruit(S,first,1)).code());
        String second=(String)authorize(160).get("mandateId");
        assertEquals("SUPERSEDED",tasks.mandate(S,PAYER,first).get("status"));
        tasks.post(S,PAYER,"REVOKE","revoke-mandate-001",second,Map.of("mandateVersion","1"));
        assertThrows(TeamFailure.class,()->mandates.recruit(S,second,1));
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
    }
    @Test void replacementPreviewRequiresDrainedFailureButCapacityBlockKeepsCancellation() {
        tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",confirmBody());
        recovery.process(recovery.due("0","client",TeamWakeups.Kind.INIT,1).getFirst());
        var dispatch=mock(TeamPorts.Dispatch.class);
        when(policy.provider(TeamPorts.Dispatch.class)).thenReturn(dispatch);
        // The owner disabled automatic changes. Manual review is independent of that consent.
        when(policy.mayPreviewReplacement(0)).thenReturn(true);
        for (String reason:List.of("DEPENDENCY","FAILED","TEAM_LIMIT")) {
            access.locked(S,(root,c)->{
                var r=c.run();
                assertTrue(r.initialized());
                for (var ref:c.refs()) if (!ref.nodeId().equals("merge")) items.get(ref.workItemId()).setStatus("failed");
                db.update("UPDATE agent_task_meta SET reward_status='blocked' WHERE task_id=?",S.taskId());
                access.advance(S,r,r.controls(false,true,false,reason,0),"BLOCKED",reason);
                return true;
            });
            when(dispatch.recoverable(any())).thenReturn("FAILED".equals(reason));
            var snapshot=tasks.snapshot(S,PAYER);
            assertEquals(reason,snapshot.get("blockedReason"));
            var actions=(List<?>)snapshot.get("allowedActions");
            assertTrue(actions.contains("CANCEL"));
            assertEquals("FAILED".equals(reason),actions.contains("PREVIEW_REPLACEMENT"));
            assertEquals("FAILED".equals(reason),actions.contains("RECOVER_FAILED"));
            assertEquals("HELD",snapshot.get("holdState"));
            assertEquals(3,((List<?>)snapshot.get("nodes")).size());
            if ("FAILED".equals(reason)) {
                when(policy.mayPreviewReplacement(0)).thenReturn(false);
                clearInvocations(policy);
                var restricted=(List<?>)tasks.snapshot(S,PAYER).get("allowedActions");
                assertFalse(restricted.contains("PREVIEW_REPLACEMENT"));
                assertTrue(restricted.containsAll(List.of("CANCEL","RECOVER_FAILED")));
                verify(policy,never()).newOrder(any());
                when(policy.mayPreviewReplacement(0)).thenReturn(true);
            }
        }
        assertEquals(1,count("HELD")); assertEquals(3,count("work"));
    }
    private AgentTaskMemberEntity working(String agent,String role) {
        var member=new AgentTaskMemberEntity().setTaskId("task").setOwnerJiacn("buyer").setAgentId(agent)
                .setMemberRole(role).setMemberStatus("working");
        member.setTenantId("0"); member.setClientId("client");
        when(members.findByTaskAndAgentForUpdate("0","client","buyer","task",agent)).thenReturn(member);
        return member;
    }
    private TeamState.Current startWork() {
        tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",confirmBody());
        recovery.process(recovery.due("0","client",TeamWakeups.Kind.INIT,1).getFirst());
        when(policy.dispatchEnabled()).thenReturn(true);
        var version=new PersonalWorkspaceVersionEntity().setOwnerJiacn("buyer").setFileId("file").setVersion(1)
                .setContentHash(HASH).setByteLength(7L).setContentMimeType("text/plain");
        version.setTenantId("0");version.setClientId("client");
        when(workspace.findVersion("0","client","buyer","file",1)).thenReturn(version);
        when(links.hasActiveExecutionInputLink("0","client","buyer","task","file",1)).thenReturn(true);
        return access.locked(S,(root,c)->{
            for (var ref:c.refs()) if (!ref.nodeId().equals("merge")) items.get(ref.workItemId()).setStatus("ready");
            return c;
        });
    }
    private void adoptDrafts() {
        access.locked(S,(root,current)->{
            for (var ref:current.refs()) {
                if (ref.nodeId().equals("merge")) items.get(ref.workItemId()).setStatus("ready");
                else {
                    store.adopt(S,1,ref.nodeId(),ref.workItemId(),"v1");
                    items.get(ref.workItemId()).setStatus("completed");
                }
            }
            return current;
        });
    }
    private AgentTaskMemberEntity signedDrafts() {
        startWork(); working("b","coordinator"); var story=working("a","worker"); adoptDrafts();
        when(policy.provider(TeamPorts.Dispatch.class)).thenReturn(dispatch);
        when(policy.provider(DispatchPorts.Native.class)).thenReturn(gateway);
        when(policy.provider(DispatchPorts.Close.class)).thenReturn(close);
        when(gateway.eligibility(any(),anyString())).thenReturn(Eligibility.READY);
        return story;
    }
    private TeamState.Current failedMerge() {
        access.locked(S,(root,c)->{
            items.get(c.ref("merge").workItemId()).setStatus("failed");
            db.update("UPDATE agent_task_meta SET reward_status='blocked' WHERE task_id=?",S.taskId());
            var r=c.run();
            access.advance(S,r,r.controls(false,true,false,"FAILED",0),"BLOCKED","FAILED");
            return null;
        });
        return access.locked(S,(root,c)->c);
    }
    private Map<String,Object> recoverMerge(TeamState.Current c) {
        return tasks.post(S,PAYER,"CONTROL","recover-failed-001","",Map.of("planId",c.run().planId(),"generation","1",
                "controlVersion",Long.toString(c.run().controlVersion()),"action","RECOVER_FAILED","targetNodeIds",List.of("merge")));
    }
    private void assertOriginalGeneration(TeamState.Current before,String action,String key) {
        assertEquals(before,access.locked(S,(root,c)->c));
        assertTrue(store.refs(S,2).isEmpty()); assertNull(store.operation(S,PAYER,action,key));
        assertEquals(3,count("work")); assertEquals(1,count("HELD"));
        assertEquals(before.run().planId(),operations.lookup(S,PAYER,"CONFIRM",CONFIRM).get("planId"));
    }
    private TeamAccess.Revision submitMerge() {
        var delivery=new TeamAccess.Delivery("delivery-1","1",HASH);
        access.locked(S,(root,c)->{
            items.get(c.ref("merge").workItemId()).setStatus("submitted");
            db.update("UPDATE agent_task_meta SET reward_status='reviewing' WHERE task_id=?",S.taskId());
            access.submitted(S,c.run().planId(),1,delivery);
            return null;
        });
        var before=access.locked(S,(root,c)->c);
        return new TeamAccess.Revision(before.run().planId(),1,before.run().controlVersion(),delivery,List.of("merge"),"调整统一措辞");
    }
    private Runnable acceptSubmitted(TeamAccess.Delivery delivery,AgentTaskFormalDeliveryDao deliveries,String key) {
        var beans=new DefaultListableBeanFactory();
        var review=new TeamClose(access,policy,store,db,work,meta,members,grants,mock(AgentTaskArtifactDao.class),deliveries,
                mock(TaskExecutionClosureDao.class),beans.getBeanProvider(TeamExchange.Gateway.class),beans.getBeanProvider(TeamReview.Thread.class));
        var command=access.locked(S,(root,c)->new TeamReview.Accept(delivery.deliveryId(),root.getTaskVersion(),1,c.run().assignmentRevision(),
                delivery.batchSha256(),c.run().planId(),c.run().allocationRevision(),c.run().allocationDigest()));
        return ()->review.accept(S,PAYER,key,command);
    }
    @Test void settlementRequiresTheSignedRolesAndBindingsBeforeDeliveryRead() {
        var worker=signedDrafts(); var delivery=submitMerge().deliveryRef();
        var lead=working("b","coordinator"); var before=access.locked(S,(root,c)->c);
        var deliveries=mock(AgentTaskFormalDeliveryDao.class); String key="review-signed-roles-01";
        var accept=acceptSubmitted(delivery,deliveries,key);
        clearInvocations(money,external,gateway); capabilityReads.clear();
        worker.setMemberRole("coordinator"); assertThrows(TeamFailure.class,accept::run); worker.setMemberRole("worker");
        lead.setMemberRole("worker"); assertThrows(TeamFailure.class,accept::run); lead.setMemberRole("coordinator");
        worker.setMemberStatus("accepted"); assertThrows(TeamFailure.class,accept::run); worker.setMemberStatus("working");
        worker.setOwnerJiacn("other"); assertThrows(TeamFailure.class,accept::run); worker.setOwnerJiacn("buyer");
        lead.setTaskId("other"); assertThrows(TeamFailure.class,accept::run); lead.setTaskId("task");
        rebindings.put("a",new TeamState.Executor("0","client","owner-a","a",99));
        assertThrows(TeamFailure.class,accept::run); rebindings.clear();
        detached.set(true); assertThrows(TeamFailure.class,accept::run); detached.set(false);
        verifyNoInteractions(deliveries,money);
        // Neither an unavailable new route nor closing the provider to new work invalidates a delivered order.
        offlineAgents.addAll(List.of("a","b")); unavailableSlots.addAll(List.of("story","copy")); policyRevision.incrementAndGet();
        assertEquals(List.of(worker,lead),access.locked(S,(root,c)->access.beneficiaries(c)));
        // This fixture has a submitted pointer, not an actual formal batch. Stop at the real batch check.
        clearInvocations(grants);
        assertThrows(TeamFailure.class,accept::run);
        verify(grants).findByGrantForUpdate("0","client","buyer","task",before.run().grantId());
        verify(deliveries).findLatestTaskForUpdate("0","client","task");
        verifyNoInteractions(money,external,gateway); assertTrue(capabilityReads.isEmpty());
        assertOriginalGeneration(before,"TEAM_ACCEPT",key);
        var snapshot=tasks.snapshot(S,PAYER);
        assertEquals(delivery,snapshot.get("deliveryRef")); assertTrue(((List<?>)snapshot.get("allowedActions")).contains("CANCEL"));
    }
    @Test void revokedParentOnlyPermitsReviewOfTheExactOriginalGrant() {
        signedDrafts(); var delivery=submitMerge().deliveryRef(); var before=access.locked(S,(root,c)->c);
        var deliveries=mock(AgentTaskFormalDeliveryDao.class); String key="review-revoked-grant-01";
        var accept=acceptSubmitted(delivery,deliveries,key);
        clearInvocations(money,members);
        var grant=parent.get(); var version=grant.getGrantVersion(); var binding=grant.getExecutorBindingId();
        grant.setState("REVOKED"); assertThrows(TeamFailure.class,accept::run);
        grant.setGrantVersion(version+2); assertThrows(TeamFailure.class,accept::run);
        grant.setGrantVersion(version+1).setExecutorBindingId(99L); assertThrows(TeamFailure.class,accept::run);
        grant.setExecutorBindingId(binding).setExecutorOwnerJiacn("other"); assertThrows(TeamFailure.class,accept::run);
        grant.setExecutorOwnerJiacn("owner-b").setState("SUPERSEDED"); assertThrows(TeamFailure.class,accept::run);
        verifyNoInteractions(members,deliveries,money);
        grant.setState("REVOKED");
        assertThrows(TeamFailure.class,()->access.locked(S,(root,c)->{access.active(c);return null;}));
        assertThrows(TeamFailure.class,accept::run); // Still no formal batch in this fixture.
        verify(deliveries).findLatestTaskForUpdate("0","client","task"); verifyNoInteractions(money);
        assertOriginalGeneration(before,"TEAM_ACCEPT",key);
    }
    @Test void revisionKeepsDeliveryWhenExecutionIsOfflineOrOverLimit() {
        signedDrafts(); var action=submitMerge(); var before=access.locked(S,(root,c)->c);
        clearInvocations(money);
        for (var denial:List.of(Eligibility.NOT_ELIGIBLE,Eligibility.BUDGET_EXCEEDED)) {
            when(gateway.eligibility(before,"merge")).thenReturn(denial);
            assertEquals(denial.name(),assertThrows(TeamFailure.class,()->access.revise(S,PAYER,"owner-thread","revision-001",action)).code());
            assertOriginalGeneration(before,"TEAM_REVISION_V1","revision-001");
            assertEquals(action.deliveryRef(),tasks.snapshot(S,PAYER).get("deliveryRef"));
        }
        verifyNoInteractions(close,money);
    }
    @Test void recoveryRechecksExecutionAfterRefusalWithoutReplacingTheHold() {
        signedDrafts(); var before=failedMerge(); clearInvocations(money,gateway);
        var wrong=Map.<String,Object>of("planId",before.run().planId(),"generation","1",
                "controlVersion",Long.toString(before.run().controlVersion()),"action","RECOVER_FAILED","targetNodeIds",List.of("shots"));
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONTROL","recover-failed-001","",wrong)).code());
        verifyNoInteractions(gateway); assertOriginalGeneration(before,"CONTROL","recover-failed-001");
        for (var denial:List.of(Eligibility.NOT_ELIGIBLE,Eligibility.BUDGET_EXCEEDED)) {
            when(gateway.eligibility(before,"merge")).thenReturn(denial);
            assertFalse(dispatch.recoverable(before));
            assertEquals(denial.name(),assertThrows(TeamFailure.class,()->recoverMerge(before)).code());
            assertOriginalGeneration(before,"CONTROL","recover-failed-001");
        }
        verifyNoInteractions(close,money);
        when(gateway.eligibility(before,"merge")).thenReturn(Eligibility.READY);
        clearInvocations(gateway);
        assertEquals("2",recoverMerge(before).get("generation"));
        verify(gateway).eligibility(before,"merge");
        verify(close).carry(before,2,List.of("merge")); verifyNoInteractions(money);
    }
    @Test void removedContributorCannotSupersedePendingDeliveryOnRevision() {
        var story=signedDrafts(); var action=submitMerge(); var delivery=action.deliveryRef();
        var before=access.locked(S,(root,c)->c);
        story.setMemberStatus("removed"); clearInvocations(workspace,links,gateway,close,money,members);
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->access.revise(S,PAYER,"owner-thread","revision-001",action)).code());
        verify(members).findByTaskAndAgentForUpdate("0","client","buyer","task","a");
        verifyNoInteractions(workspace,links,gateway,close,money);
        assertOriginalGeneration(before,"TEAM_REVISION_V1","revision-001");
        var snapshot=tasks.snapshot(S,PAYER);
        assertEquals(delivery,snapshot.get("deliveryRef")); assertEquals("reviewing",snapshot.get("status"));
        assertEquals("submitted",items.get(before.ref("merge").workItemId()).getStatus());
        assertTrue(((List<?>)snapshot.get("allowedActions")).containsAll(List.of("CANCEL","ACCEPT")));
    }
    @Test void changedContributorRoleBlocksFailedRecoveryBeforeCarryOrInputRead() {
        var story=signedDrafts(); var before=failedMerge();
        assertTrue(dispatch.recoverable(before));
        story.setMemberRole("coordinator"); clearInvocations(workspace,links,gateway,close,money);
        var snapshot=tasks.snapshot(S,PAYER); var actions=(List<?>)snapshot.get("allowedActions");
        assertFalse(actions.contains("RECOVER_FAILED")); assertTrue(actions.contains("CANCEL"));
        assertEquals("blocked",snapshot.get("status")); assertEquals("HELD",snapshot.get("holdState"));
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->dispatch.recover(before,List.of("merge"))).code());
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->recoverMerge(before)).code());
        verifyNoInteractions(workspace,links,gateway,close,money);
        assertOriginalGeneration(before,"CONTROL","recover-failed-001");
    }
    @Test void sameRosterRecoveryReusesAdoptedDraftsAndOriginalHoldOnReplay() {
        var story=signedDrafts(); var before=failedMerge();
        policyRevision.incrementAndGet(); clearInvocations(money);
        assertTrue(((List<?>)tasks.snapshot(S,PAYER).get("allowedActions")).contains("RECOVER_FAILED"));
        var result=recoverMerge(before); assertEquals("2",result.get("generation"));
        story.setMemberStatus("removed");
        assertEquals(result,recoverMerge(before));
        verify(close).carry(before,2,List.of("merge")); verifyNoInteractions(money);
        var after=access.locked(S,(root,c)->c);
        assertEquals(before.run().reserveTransactionId(),after.run().reserveTransactionId());
        assertEquals("running",tasks.snapshot(S,PAYER).get("status"));
        assertEquals(4,count("work")); assertEquals(1,count("HELD"));
        assertNotEquals(before.ref("merge").workItemId(),after.ref("merge").workItemId());
        for (String id:List.of("social","shots")) {
            assertEquals(before.ref(id).workItemId(),after.ref(id).workItemId());
            assertEquals("v1",after.ref(id).adoptedVersion()); assertEquals(1,after.ref(id).reusedFromGeneration());
        }
    }
    @Test void removedMemberCannotContinueButIndependentBranchRemainsAuthorized() {
        var c=startWork(); var plan=c.run().planId();
        working("b","coordinator"); var story=working("a","worker");
        var copy=c.frozen().target("copy");
        String shots=c.ref("shots").workItemId(),social=c.ref("social").workItemId();
        assertEquals(c.frozen().target("story"),access.requireTarget(S,plan,1,"shots",shots,executor("a"),true));
        story.setMemberStatus("removed");
        assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"shots",shots,executor("a"),false));
        assertEquals(copy,access.requireTarget(S,plan,1,"social",social,executor("b"),true));
    }
    @Test void revokedContributorStopsMergeButNotOwnerLookup() {
        var c=startWork(); var plan=c.run().planId();
        working("b","coordinator"); var story=working("a","worker"); adoptDrafts();
        var copy=c.frozen().target("copy"); String merge=c.ref("merge").workItemId();
        // A changed new-order policy or a disconnected producer does not invalidate a signed draft.
        policyRevision.incrementAndGet(); offlineAgents.add("a");
        capabilityReads.clear();
        assertEquals(copy,access.requireTarget(S,plan,1,"merge",merge,executor("b"),true));
        assertEquals(2,capabilityReads.size());
        story.setMemberStatus("removed"); clearInvocations(workspace,links);
        for (boolean start:List.of(true,false))
            assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"merge",merge,executor("b"),start)).code());
        verifyNoInteractions(workspace,links);
        assertEquals(plan,operations.lookup(S,PAYER,"CONFIRM",CONFIRM).get("planId"));
        assertTrue(((List<?>)tasks.snapshot(S,PAYER).get("allowedActions")).contains("CANCEL"));
        assertEquals(1,count("HELD"));
    }
    @Test void priorAdoptionDoesNotTransferAuthorityToNewBinding() {
        var c=startWork(); var plan=c.run().planId();
        working("b","coordinator"); working("a","worker"); adoptDrafts();
        String merge=c.ref("merge").workItemId();
        assertEquals(c.frozen().target("copy"),access.requireTarget(S,plan,1,"merge",merge,executor("b"),false));
        rebindings.put("a",new TeamState.Executor("0","client","owner-a","a",99));
        assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"merge",merge,executor("b"),false));
    }
    @Test void revokedParentStopsMergeBeforeMemberAndInputReadsButPreservesOwnerLookup() {
        var c=startWork(); var plan=c.run().planId();
        working("b","coordinator"); working("a","worker"); adoptDrafts();
        String merge=c.ref("merge").workItemId();
        assertEquals(c.frozen().target("copy"),access.requireTarget(S,plan,1,"merge",merge,executor("b"),false));
        parent.get().setState("REVOKED"); clearInvocations(members,workspace,links);
        assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"merge",merge,executor("b"),false));
        verifyNoInteractions(members,workspace,links);
        assertEquals(plan,operations.lookup(S,PAYER,"CONFIRM",CONFIRM).get("planId"));
        assertTrue(((List<?>)tasks.snapshot(S,PAYER).get("allowedActions")).contains("CANCEL"));
    }
    @Test void nextDispatchPollDoesNotInvalidateTheDisplayedQuestion() {
        signedDrafts(); var c=access.locked(S,(root,current)->current);
        items.get(c.ref("merge").workItemId()).setStatus("pending");
        var field=new TeamAccess.Field("day","Date",List.of(new TeamAccess.Option("a","A"),new TeamAccess.Option("b","B")));
        var question=new TeamAccess.Question("q1",HASH,List.of(field),List.of("merge"));
        when(close.askIfNeeded(any())).thenAnswer(call->access.askIfNeeded(call.getArgument(0),(current,sink)->Optional.of(question)));
        when(meta.updateStatusByVersionInOwnerScope(eq("0"),eq("client"),eq("buyer"),eq("task"),anyLong(),eq("blocked"),isNull(),isNull(),isNull()))
                .thenAnswer(call->db.update("UPDATE agent_task_meta SET reward_status='blocked',task_version=task_version+1 WHERE task_id=? AND task_version=?",
                        S.taskId(),call.<Long>getArgument(4)));
        var rows=new DispatchStore(db);
        var pump=new TeamDispatchPump(access,policy,store,rows,new DispatchWork(work,meta),60000L);
        var job=new TeamDispatchJob(mock(CronScheduleService.class),new FixedTenantAdmissionPolicy("0","client"),mock(TeamWakeups.class),rows,pump,
                new MockEnvironment().withProperty("cyf.team.dispatch-enabled","true"),new DefaultListableBeanFactory().getBeanProvider(SchedulingReadiness.class));
        job.onApplicationEvent(null);
        var tick=new ScheduledInvocation("0",new ScheduleKey("client",job.getName(),"cron:100",""),1);
        job.executeScheduled(tick);
        var displayed=tasks.snapshot(S,PAYER);
        assertEquals("blocked",displayed.get("status")); assertEquals(question,displayed.get("question"));
        assertEquals("QUESTION",displayed.get("blockedReason"));
        long beforePoll=System.currentTimeMillis();
        job.executeScheduled(tick);
        var refreshed=tasks.snapshot(S,PAYER);
        for (var k:List.of("taskVersion","controlVersion","eventVersion","question")) assertEquals(displayed.get(k),refreshed.get(k),k);
        verify(close).askIfNeeded(any()); verifyNoInteractions(gateway);
        long nextPoll=store.run(S).nextWakeAt();
        assertTrue(nextPoll>=beforePoll+5000 && nextPoll<=System.currentTimeMillis()+5000);
        var body=Map.<String,Object>of("planId",displayed.get("planId"),"generation",displayed.get("generation"),
                "controlVersion",displayed.get("controlVersion"),"questionId","q1","basisDigest",HASH,
                "choices",List.of(Map.of("fieldId","day","optionId","b")));
        var answer=tasks.post(S,PAYER,"ANSWER","answer-after-poll-01","",body);
        assertEquals(answer,tasks.post(S,PAYER,"ANSWER","answer-after-poll-01","",body));
        assertEquals(1,count("decision")); assertTrue(access.pending(S,1).isEmpty());
    }
    @Test void answeringWhilePausedDoesNotResumeOrAuthorizeAnotherParticipant() {
        var c=startWork(); var plan=c.run().planId();
        var lead=working("b","coordinator"); working("a","worker"); adoptDrafts();
        String merge=c.ref("merge").workItemId();
        var target=c.frozen().target("copy");
        assertEquals(target,access.requireTarget(S,plan,1,"merge",merge,executor("b"),true));
        var field=new TeamAccess.Field("day","Date",List.of(new TeamAccess.Option("a","A"),new TeamAccess.Option("b","B")));
        access.ask(S,plan,1,new TeamAccess.Question("q1",HASH,List.of(field),List.of("merge")));
        assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"merge",merge,executor("b"),true));
        var pause=Map.<String,Object>of("planId",plan,"generation","1","controlVersion","3","action","PAUSE_NEW");
        tasks.post(S,PAYER,"CONTROL","pause-question-001","",pause);
        var waiting=tasks.snapshot(S,PAYER);
        assertEquals(true,waiting.get("paused"));assertTrue(((List<?>)waiting.get("allowedActions")).contains("ANSWER"));
        var body=Map.<String,Object>of("planId",plan,"generation","1","controlVersion","4","questionId","q1",
                "basisDigest",HASH,"choices",List.of(Map.of("fieldId","day","optionId","b")));
        var answer=tasks.post(S,PAYER,"ANSWER","answer-paused-001","",body);
        assertEquals("5",answer.get("controlVersion"));assertEquals(1,count("decision"));
        var paused=tasks.snapshot(S,PAYER);
        assertEquals(true,paused.get("paused"));assertFalse(paused.containsKey("question"));
        assertEquals(List.of("CANCEL","RESUME"),paused.get("allowedActions"));
        assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"merge",merge,executor("b"),true));
        var resume=Map.<String,Object>of("planId",plan,"generation","1","controlVersion","5","action","RESUME");
        tasks.post(S,PAYER,"CONTROL","resume-question-01","",resume);
        assertEquals(answer,tasks.post(S,PAYER,"ANSWER","answer-paused-001","",body));
        assertEquals(1,count("decision"));assertEquals(false,tasks.snapshot(S,PAYER).get("paused"));
        assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"merge",merge,executor("a"),true));
        assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"shots",c.ref("shots").workItemId(),executor("a"),false));
        assertEquals(target,access.requireTarget(S,plan,1,"merge",merge,executor("b"),true));
        lead.setMemberStatus("removed");
        assertThrows(TeamFailure.class,()->access.requireTarget(S,plan,1,"merge",merge,executor("b"),false));
        assertEquals(1,count("HELD"));
    }
    @Test void decisionChecksTheSignedBranchBeforeReadingEitherDraftOrWritingChat() {
        var c=startWork(); var plan=c.run().planId();
        var lead=working("b","coordinator"); var story=working("a","worker"); adoptDrafts();
        var merge=items.get(c.ref("merge").workItemId()); merge.setStatus("pending");
        var field=new TeamAccess.Field("day","Date",List.of(new TeamAccess.Option("a","A"),new TeamAccess.Option("b","B")));
        var q=new TeamAccess.Question("q1",HASH,List.of(field),List.of("merge"));
        var reads=new AtomicInteger();
        java.util.function.Supplier<Boolean> ask=()->access.locked(S,(root,current)->access.askIfNeeded(current,(checked,sink)->{
            assertEquals("merge",sink.nodeId()); reads.incrementAndGet(); return Optional.of(q);
        }));
        story.setMemberStatus("removed");
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,ask::get).code());
        story.setMemberStatus("working");
        rebindings.put("a",new TeamState.Executor("0","client","owner-a","a",99));
        assertThrows(TeamFailure.class,ask::get);
        assertEquals(0,reads.get()); assertTrue(access.pending(S,1).isEmpty());
        rebindings.clear(); policyRevision.incrementAndGet(); offlineAgents.add("a");
        assertTrue(ask.get()); assertEquals(1,reads.get());
        var body=Map.<String,Object>of("planId",plan,"generation","1","controlVersion","3","questionId","q1",
                "basisDigest",HASH,"choices",List.of(Map.of("fieldId","day","optionId","a")));
        String key="answer-revalidate-01";
        Runnable answer=()->tasks.post(S,PAYER,"ANSWER",key,"",body);
        var chat=policy.provider(TeamPorts.Chat.class);
        lead.setMemberRole("worker");
        assertThrows(TeamFailure.class,answer::run); lead.setMemberRole("coordinator");
        story.setMemberStatus("removed");
        assertThrows(TeamFailure.class,answer::run); story.setMemberStatus("working");
        rebindings.put("a",new TeamState.Executor("0","client","owner-a","a",99));
        assertThrows(TeamFailure.class,answer::run); rebindings.clear();
        merge.setStatus("running"); assertThrows(TeamFailure.class,answer::run); merge.setStatus("pending");
        parent.get().setState("REVOKED"); assertThrows(TeamFailure.class,answer::run);
        verify(chat,never()).answer(any(),anyString(),anyString(),anyMap());
        assertNull(store.operation(S,PAYER,"ANSWER",key)); assertEquals(0,count("decision"));
        assertEquals(q,access.pending(S,1).orElseThrow()); assertEquals(1,count("HELD"));
        assertTrue(((List<?>)tasks.snapshot(S,PAYER).get("allowedActions")).contains("CANCEL"));
        parent.get().setState("ACTIVE");
        var receipt=tasks.post(S,PAYER,"ANSWER",key,"",body);
        story.setMemberStatus("removed");
        assertEquals(receipt,operations.lookup(S,PAYER,"ANSWER",key));
        assertEquals(receipt,tasks.post(S,PAYER,"ANSWER",key,"",body));
        verify(chat).answer(any(),eq("q1"),eq(HASH),anyMap()); assertEquals(1,count("decision"));
    }
    @Test void questionRequiresAdoptedBasisAndExactlyOneMatchingDecision() {
        var signed=tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",confirmBody());
        var plan=(String)signed.get("planId");
        recovery.process(recovery.due("0","client",TeamWakeups.Kind.INIT,1).getFirst());
        var field=new TeamAccess.Field("day","Date",List.of(new TeamAccess.Option("a","A"),new TeamAccess.Option("b","B")));
        var q=new TeamAccess.Question("q1",HASH,List.of(field),List.of("merge"));
        working("b","coordinator"); working("a","worker");
        assertThrows(TeamFailure.class,()->access.ask(S,plan,1,q));
        access.locked(S,(root,c)->{
            for (var ref:c.refs()) if (!ref.nodeId().equals("merge")) {
                store.adopt(S,1,ref.nodeId(),ref.workItemId(),"v1"); items.get(ref.workItemId()).setStatus("completed");
            }
            return true;
        });
        access.ask(S,plan,1,q);
        assertEquals(q,access.pending(S,1).orElseThrow());
        var body=new HashMap<String,Object>(Map.of("planId",plan,"generation","1","controlVersion","3","questionId","q1",
                "basisDigest","b".repeat(64),"choices",List.of(Map.of("fieldId","day","optionId","a"))));
        String key="answer-request-0001";
        assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"ANSWER",key,"",body));
        body.put("basisDigest",HASH);
        var result=tasks.post(S,PAYER,"ANSWER",key,"",body);
        assertEquals(result,tasks.post(S,PAYER,"ANSWER",key,"",body));
        assertEquals("4",result.get("controlVersion")); assertEquals("decision-1",result.get("decisionId"));
        assertEquals(1,count("decision")); assertTrue(access.pending(S,1).isEmpty());
        assertThrows(TeamFailure.class,()->access.ask(S,plan,1,new TeamAccess.Question("q2",HASH,q.fields(),q.affectedNodeIds())));
        body.put("choices",List.of(Map.of("fieldId","day","optionId","b")));
        assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"ANSWER","answer-request-0002","",body));
        assertEquals(1,count("decision"));
    }
    private TeamWakeups.Due nextRecruit() {
        return recovery.due("0","client",TeamWakeups.Kind.RECRUIT,1).getFirst();
    }
    private long recruitAt() {
        return db.queryForObject("SELECT recruit_at FROM agent_team_mandate WHERE mandate_status='ACTIVE'",Long.class);
    }
    private TeamPorts.Provider installOrderGate(TeamPorts.Part observed) {
        var env=new MockEnvironment();
        Map.ofEntries(Map.entry("enabled","true"),Map.entry("dispatch-enabled","true"),Map.entry("templates","campaign:1"),
                Map.entry("preferred-counts","2"),Map.entry("policy-revision","r1"),Map.entry("fee-revision","fee1"),
                Map.entry("max-members","2"),Map.entry("max-parallel","2"),Map.entry("search-budget","50"),
                Map.entry("max-changes","2"),Map.entry("quote-seconds","600")).forEach((k,v)->env.setProperty("cyf.team."+k,v));
        var beans=new DefaultListableBeanFactory();
        beans.registerSingleton("money",money);
        beans.registerSingleton("usage",mock(TeamBilling.Usage.class));
        for (var part:TeamPorts.Part.values()) {
            TeamPorts.Provider adapter=switch (part) {
                case DISPATCH -> mock(TeamPorts.Dispatch.class);
                case CHAT -> policy.provider(TeamPorts.Chat.class);
                default -> mock(TeamPorts.Provider.class);
            };
            when(adapter.part()).thenReturn(part); when(adapter.ready(S)).thenReturn(true);
            beans.registerSingleton(part.name(),adapter);
        }
        var gate=new TeamPolicy(env,beans.getBeanProvider(TeamBilling.class),beans.getBeanProvider(TeamPorts.Provider.class),
                beans.getBeanProvider(TeamBilling.Usage.class));
        when(policy.newOrder(S)).thenAnswer(call->gate.newOrder(S));
        return beans.getBean(observed.name(),TeamPorts.Provider.class);
    }
    @Test void dispatchLeadershipLostAfterPollRetriesShortMandateBeforeExpiry() {
        var dispatch=installOrderGate(TeamPorts.Part.DISPATCH);
        var id=(String)authorize(160,List.of("a"),20000).get("mandateId");
        var original=store.mandate(S,id);
        clearInvocations(dispatch);
        when(dispatch.ready(S)).thenReturn(true,false,true);
        assertTrue(dispatch.ready(S)); // Outer poll passes, then newOrder loses the leader for this hint.
        var hint=nextRecruit();
        long before=System.currentTimeMillis();
        var failure=assertThrows(TeamFailure.class,()->recovery.process(hint));
        assertEquals("TEAM_UNAVAILABLE",failure.code()); assertEquals(503,failure.status());
        long next=recruitAt();
        assertTrue(next>=before+1000 && next<original.expiresAt());
        assertEquals(original,store.mandate(S,id)); assertNull(store.run(S));
        verify(money,never()).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        verify(money,never()).hold(any(),anyString(),anyString(),anyString());
        assertEquals(0,count("work")); assertEquals(0,count("HELD"));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(hint));
        db.update("UPDATE agent_team_mandate SET recruit_at=1 WHERE recruit_at=?",next);
        var retry=nextRecruit();
        assertEquals(TeamWakeups.Outcome.SIGNED,recovery.process(retry));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(retry));
        assertEquals("CONSUMED",store.mandate(S,id).status());
        verify(dispatch,times(3)).ready(S);
        verify(money).hold(any(),anyString(),anyString(),anyString());
        assertEquals(1,count("HELD"));
    }
    @Test void otherUnavailableProvidersKeepNormalRecruitBackoff() {
        var chat=installOrderGate(TeamPorts.Part.CHAT);
        var id=(String)authorize(160,List.of("a"),20000).get("mandateId");
        when(chat.ready(S)).thenReturn(false);
        var hint=nextRecruit();
        assertEquals(503,assertThrows(TeamFailure.class,()->recovery.process(hint)).status());
        assertEquals(store.mandate(S,id).expiresAt(),recruitAt());
        assertEquals(0,count("HELD"));
    }
    @Test void restartWaitsForBothRuntimeAndDeclarationThenConsumesTheSameMandateOnlyOnce() {
        var id=authorizeRankedStories();
        var original=store.mandate(S,id);
        offlineAgents.add("c"); // Even an unselected candidate must still match the full authorization.
        var first=nextRecruit();
        assertThrows(TeamFailure.class,()->recovery.process(first));
        assertTrue(recruitAt()>first.at() && recruitAt()<original.expiresAt());
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(first));
        offlineAgents.clear(); unavailableSlots.add("copy"); // reconnected but not declared yet
        db.update("UPDATE agent_team_mandate SET recruit_at=1");
        var second=nextRecruit();
        long before=System.currentTimeMillis();
        assertThrows(TeamFailure.class,()->recovery.process(second));
        assertTrue(recruitAt()>before && recruitAt()<=System.currentTimeMillis()+30000);
        assertEquals(original,store.mandate(S,id));
        verify(money,never()).selectableOffers(any(),anyString(),anyList());
        verify(money,never()).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals(0,count("HELD")); assertEquals(0,count("work"));
        unavailableSlots.clear(); db.update("UPDATE agent_team_mandate SET recruit_at=2");
        var retry=nextRecruit();
        assertEquals(TeamWakeups.Outcome.SIGNED,recovery.process(retry));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(retry));
        assertEquals(store.mandate(S,id).operationId(),mandates.recruit(S,id,1).get("operationId"));
        verify(money).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        verify(money).hold(any(),anyString(),anyString(),anyString());
        assertEquals(1,count("HELD"));
    }
    @Test void reconnectAfterExpiryCannotStartRecruitment() {
        var id=(String)authorize(160).get("mandateId");
        unavailableSlots.add("story");
        var hint=nextRecruit();
        assertThrows(TeamFailure.class,()->recovery.process(hint));
        unavailableSlots.clear(); db.update("UPDATE agent_team_mandate SET recruit_at=1,expires_at=2");
        assertEquals(TeamWakeups.Outcome.EXPIRED,recovery.process(nextRecruit()));
        assertEquals("EXPIRED",store.mandate(S,id).status());
        verify(money,never()).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        assertEquals(0,count("HELD"));
    }
    @Test void offlineDoesNotMaskChangedAuthorizationOrPermitAnotherCandidate() {
        var id=authorizeRankedStories();
        offlineAgents.add("c"); policyRevision.incrementAndGet();
        var hint=nextRecruit();
        assertEquals("MANDATE_STALE",assertThrows(TeamFailure.class,()->recovery.process(hint)).code());
        assertEquals(store.mandate(S,id).expiresAt(),recruitAt());
        verify(money,never()).selectableOffers(any(),anyString(),anyList());
        assertEquals(0,count("HELD"));
    }
    @Test void lostCapabilityIsNotAMissingDeclaration() {
        var id=(String)authorize(160).get("mandateId");
        db.update("UPDATE agent_team_capability SET enabled=0 WHERE agent_id='a'");
        unavailableSlots.add("copy");
        var hint=nextRecruit();
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->recovery.process(hint)).code());
        assertEquals(store.mandate(S,id).expiresAt(),recruitAt());
        assertEquals(0,count("HELD"));
    }
    @Test void declarationLostDuringSigningRollsBackAndRevocationBeatsRetry() {
        var id=(String)authorize(160).get("mandateId");
        doAnswer(call->{
            unavailableSlots.add("story");
            return new HashSet<TeamBilling.Member>(call.<List<TeamBilling.Member>>getArgument(2));
        }).when(money).selectableOffers(any(),anyString(),anyList());
        var hint=nextRecruit();
        assertThrows(TeamFailure.class,()->recovery.process(hint));
        assertTrue(recruitAt()>hint.at() && recruitAt()<store.mandate(S,id).expiresAt());
        unavailableSlots.clear(); db.update("UPDATE agent_team_mandate SET recruit_at=1");
        var retry=nextRecruit();
        tasks.post(S,PAYER,"REVOKE","revoke-mandate-001",id,Map.of("mandateVersion","1"));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(retry));
        verify(money).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        verify(money,never()).hold(any(),anyString(),anyString(),anyString());
        assertEquals(0,count("work"));
    }
    @Test void recoveryIsPartitionedReplaySafeAndCannotRebindAfterIdentityLoss() {
        authorize(160);
        var recruit=TeamWakeups.Kind.RECRUIT; var init=TeamWakeups.Kind.INIT;
        assertTrue(recovery.due("0","other",recruit,10).isEmpty());
        var hint=recovery.due("0","client",recruit,10).getFirst();
        assertEquals(TeamWakeups.Outcome.SIGNED,recovery.process(hint));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(hint));
        assertEquals(1,count("HELD"));
        var pending=recovery.due("0","client",init,10).getFirst();
        detached.set(true);
        assertThrows(TeamFailure.class,()->recovery.process(pending));
        assertEquals(0,count("thread"));
        assertTrue(recovery.due("0","client",init,10).isEmpty());
        db.update("UPDATE agent_team_intent SET next_wake_at=1 WHERE kind='INIT'");
        detached.set(false); policyRevision.incrementAndGet(); // closing new business does not revoke a signed order
        unavailableSlots.add("story"); // new-order route checks must not block in-flight recovery
        var retry=recovery.due("0","client",init,10).getFirst();
        assertEquals(TeamWakeups.Outcome.INITIALIZED,recovery.process(retry));
        assertEquals(TeamWakeups.Outcome.SUPERSEDED,recovery.process(retry));
        assertEquals(1,count("thread"));
        access.locked(S,(root,c)->{assertTrue(c.run().initialized()); assertEquals(2,c.run().controlVersion()); return true;});
        parent.get().setState("REVOKED");
        assertThrows(TeamFailure.class,()->access.locked(S,(root,c)->{access.active(c); return true;}));
    }
    @Test void onlyTheBoundLeadCanProposeAndLateRevokeReturnsTheSignedOperation() {
        String id=(String)authorize(160).get("mandateId");
        var proposal=new TeamPorts.Recruitment.Proposal(id,1,"campaign:1",Map.of("copy","b","story","a"));
        var impersonator=new TeamState.Executor("0","client","buyer","b",binding("b"));
        assertThrows(TeamFailure.class,()->mandates.propose(S,impersonator,proposal));
        var lead=new TeamState.Executor("0","client","owner-b","b",binding("b"));
        var expanded=new TeamPorts.Recruitment.Proposal(id,1,"campaign:1",Map.of("copy","b","story","c"));
        assertThrows(TeamFailure.class,()->mandates.propose(S,lead,expanded));
        assertEquals(0,count("HELD"));
        var signed=mandates.propose(S,lead,proposal);
        assertEquals(signed,mandates.propose(S,lead,proposal));
        var late=tasks.post(S,PAYER,"REVOKE","late-revocation-001",id,Map.of("mandateVersion","1"));
        assertEquals("CONSUMED",late.get("status")); assertEquals(signed.get("operationId"),late.get("operationId"));
        assertEquals(late,operations.lookup(S,PAYER,"REVOKE","late-revocation-001"));
        assertEquals(1,count("HELD"));
    }
    @Test void sameKeyRacersShareOneReceiptAndControlCas() throws Exception {
        var body=confirmBody();
        var start=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            Callable<Map<String,Object>> submit=()->{start.await(); return tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",body);};
            var first=pool.submit(submit); var second=pool.submit(submit); start.countDown();
            assertEquals(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS));
        }
        assertEquals(1,count("HELD")); assertEquals(3,count("work"));
        var pause=Map.of("planId",body.get("planId"),"generation","1","controlVersion","1","action","PAUSE_NEW");
        var saved=tasks.post(S,PAYER,"CONTROL","pause-request-0001","",pause);
        assertEquals("2",saved.get("controlVersion"));
        assertEquals(saved,tasks.post(S,PAYER,"CONTROL","pause-request-0001","",pause));
        assertThrows(TeamFailure.class,()->tasks.post(S,PAYER,"CONTROL","pause-request-0002","",pause));
        assertThrows(TeamFailure.class,()->tasks.post(S,"owner-b","CONTROL","pause-request-0003","",pause));
        access.locked(S,(root,c)->{assertTrue(c.run().paused()); assertEquals(2,c.run().eventVersion()); return true;});
    }
    @Test void competingDelegatedAndDirectT1HaveOneWinner() throws Exception {
        String id=(String)authorize(160).get("mandateId"); var direct=confirmBody();
        var start=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->{start.await(); return mandates.recruit(S,id,1);});
            var second=pool.submit(()->{start.await(); return tasks.post(S,PAYER,"CONFIRM",CONFIRM,"",direct);});
            start.countDown(); int winners=0;
            for (var f:List.of(first,second)) try {
                assertEquals("COMMITTED",f.get(15,TimeUnit.SECONDS).get("state")); winners++;
            } catch (ExecutionException rejected) { assertInstanceOf(TeamFailure.class,rejected.getCause()); }
            assertEquals(1,winners); assertEquals(1,count("HELD")); assertEquals(3,count("work"));
        }
        var m=tasks.mandate(S,PAYER,id);
        if (m.get("status").equals("CONSUMED")) assertEquals(m.get("operationId"),mandates.recruit(S,id,1).get("operationId"));
        else assertEquals("SUPERSEDED",m.get("status"));
    }
}
