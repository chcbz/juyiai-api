package cn.jia.agent.service.impl.team.replacement;

import cn.jia.agent.config.TeamPlanSchemaInitializer;
import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.Eligibility;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling;
import java.util.*;
import java.util.function.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Private SQL only. Real run, history, quote/receipt codecs and mutation transaction. No external provider. */
class TeamReplacementMySqlTest extends SkillManagementMySqlFixture {
    private final TeamScope s=new TeamScope("0","client","buyer","task");
    private final DispatchPorts.Native nativePort=mock(DispatchPorts.Native.class);
    private final TeamBilling billing=mock(TeamBilling.class);
    private final DispatchPorts.Replacement graph=mock(DispatchPorts.Replacement.class);
    private final AgentTaskExecutionGrantDao grants=mock(AgentTaskExecutionGrantDao.class);
    private final AgentTaskMemberDao members=mock(AgentTaskMemberDao.class);
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private TeamStore store;
    private Current c;
    private TeamReplacement service;
    private TeamOperations ops;
    private final TeamPolicy policy=mock(TeamPolicy.class);
    private final TeamCandidates candidates=mock(TeamCandidates.class);
    private int price=59;
    private static Target actor(String slot,String id,long binding) {
        return new Target(slot,new Executor("0","client","provider",id,binding),1,"cap","a".repeat(64),id,false);
    }
    private TeamBilling.Quote priceLines(String digest,List<TeamBilling.Member> line,long limit) {
        db.update("INSERT INTO probe VALUES (?)",price);
        return new TeamBilling.Quote("quote",digest,"fee",0,limit,List.of(
                new TeamBilling.Line(line.getFirst(),"o1",101,0,101),new TeamBilling.Line(line.getLast(),"o2",price,0,price)),
                101+price,0,line.getLast().agentId().repeat(64));
    }
    @BeforeEach void setup() throws Exception {
        String schema="swap_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE DATABASE "+schema+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        var source=source(schema); db=new JdbcTemplate(source); tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        new TeamPlanSchemaInitializer(db).afterPropertiesSet(); store=new TeamStore(db);
        db.execute("CREATE TABLE agent_task_meta(tenant_id varchar(50),client_id varchar(50),owner_jiacn varchar(50),task_id varchar(100),"
                +"assigned_agent_id varchar(100),coordinator_agent_id varchar(100),assigned_at bigint,update_time bigint,reward_status varchar(20),task_version bigint,collaboration_mode varchar(20))");
        db.update("INSERT INTO agent_task_meta VALUES ('0','client','buyer','task','a','a',1,1,'blocked',8,'team')");
        db.execute("CREATE TABLE probe(amount bigint)");
        var root=new AgentTaskMetaEntity().setTaskVersion(8L).setRewardStatus("blocked").setReviewRequired(false).setRiskLevel("low");
        var authority=mock(TeamAuthority.class); var materials=mock(TeamMaterials.class);
        var signing=mock(TeamSigning.class); var work=mock(AgentTaskWorkItemDao.class);
        var plans=new TeamPlans(policy,store); ops=new TeamOperations(authority,store,materials,candidates);
        var rules=new TeamPolicy.Rules("r","fee",3,2,50,2,600,List.of(2),List.of("campaign:1"),true);
        when(policy.newOrder(s)).thenReturn(rules); when(policy.billing()).thenReturn(billing);
        when(policy.provider(DispatchPorts.Native.class)).thenReturn(nativePort);
        when(nativePort.eligibility(any(),anyString())).thenAnswer(call->
                "c".equals(((Current)call.getArgument(0)).frozen().target("story").executor().agentId()) ? Eligibility.READY : Eligibility.NOT_ELIGIBLE);
        var input=new cn.jia.agent.service.AgentTaskExecutionGrantService.AuthorizedInput("file",1,"INPUT","text/plain",10,"a".repeat(64));
        var facts=new TeamMaterials.Facts(8,1,"req","cat",List.of(input)); when(materials.facts(s,root)).thenReturn(facts);
        var alt=actor("story","c",3); var pick=new TeamCandidates.Pick("story","c");
        when(candidates.pool(eq(s),any(),eq(List.of(pick)),eq(0),anyBoolean())).thenReturn(new TeamCandidates.Pool(Map.of(pick,new TeamCandidates.Ranked(alt,9,0)),false));
        var copy=new TeamCandidates.Pick("copy","a");
        when(candidates.pool(eq(s),any(),eq(List.of(copy,pick)),eq(0),eq(false))).thenReturn(new TeamCandidates.Pool(Map.of(
                copy,new TeamCandidates.Ranked(actor("copy","a",1),9,0),pick,new TeamCandidates.Ranked(alt,9,0)),false));
        var template=TeamTemplates.resolve("campaign:1",List.of("shots","social"));
        var plan=template.compile(Map.of("copy","a","story","b"),
                List.of(new TeamPlan.Source("brief","file","1","a".repeat(64),10)),2);
        when(billing.quoteBest(eq(s.billing()),eq("payer"),eq("campaign:1"),anyList(),anyLong(),eq(Long.MAX_VALUE))).thenAnswer(call->{
            var proposal=call.<List<TeamBilling.Proposal>>getArgument(3).getFirst();
            return Optional.of(priceLines(proposal.planDigest(),proposal.members(),call.getArgument(4)));
        });
        when(billing.quoteReplacement(eq(s.billing()),eq("payer"),eq("campaign:1"),anyString(),anyList(),anyLong(),
                eq(1L),eq("b".repeat(64)))).thenAnswer(call->priceLines(call.getArgument(3),call.getArgument(4),call.getArgument(5)));
        var terms=new TeamPlans.Terms(s,"payer",facts,rules,"MANUAL",
                Map.of("enabled",true,"lockedSlots",List.of(),"alternates",List.of(Map.of("slot","story","agentId","c")),
                        "maxChanges",1,"expiresAtMs",Long.toString(Long.MAX_VALUE)),List.of(alt),"","",Long.MAX_VALUE);
        var initial=new TeamCandidates.Match(List.of(actor("copy","a",1),actor("story","b",2)),10,0);
        var frozen=plans.choose(terms,template,plan.sources(),List.of(initial),Long.MAX_VALUE);
        var r=new Run(frozen.planId(),1,7,"team1_old",1,2,4,false,true,true,0,1,"reserve",1,"b".repeat(64),"HELD","FAILED",0);
        c=new Current(s,r,frozen,List.of(new NodeRef("merge","merge","",0),new NodeRef("shots","shots","",0),new NodeRef("social","social","1",0)));
        tx.executeWithoutResult(status->{
            plans.persist(s,frozen); store.start(s,r); c.refs().forEach(ref->store.ref(s,1,ref));
            store.intent(s,r,"INIT","a",1); store.initialize(s,r.planId(),1,"thread",1);
            db.update("INSERT INTO agent_team_attempt(tenant_id,client_id,owner_jiacn,task_id,work_item_id,attempt_no,execution_id,run_id,generation,node_id,phase,active,version,binding_json,evidence_json,next_wake_at) "
                    +"VALUES ('0','client','buyer','task','shots',1,'e','r',1,'shots','FAILED',0,1,'{}','{}',1)");
        });
        var history=plan.nodes().stream().map(n->new AgentTaskWorkItemEntity().setWorkItemId(n.nodeId()).setWorkType(TeamState.WORK_TYPE)
                .setAssigneeAgentId(frozen.target(n.slot()).executor().agentId()).setAttemptCount(1)
                .setStatus(Map.of("shots","failed","social","completed","merge","pending").get(n.nodeId()))).toList();
        when(work.listByTaskForUpdate("0","client","buyer","task",501)).thenReturn(history);
        when(authority.current(s,root)).thenReturn(c);
        doAnswer(call->{ Function<AgentTaskMetaEntity,Object> action=call.getArgument(1); return tx.execute(status->action.apply(root)); }).when(authority).root(eq(s),any());
        doAnswer(call->{ BiFunction<AgentTaskMetaEntity,Current,Object> action=call.getArgument(1); return tx.execute(status->action.apply(root,c)); }).when(authority).locked(eq(s),any());
        doAnswer(call->{ Run next=call.getArgument(2); store.advance(s,r.eventVersion(),next); store.intent(s,next,"REPLACED",call.getArgument(4),1); return null; })
                .when(authority).advance(eq(s),eq(r),any(),eq("REPLACED"),anyString());
        when(grants.supersedeActiveForTask(eq("0"),eq("client"),eq("buyer"),eq("task"),anyLong())).thenReturn(1);
        for (var t:frozen.targets()) when(members.findByTaskAndAgentForUpdate("0","client","buyer","task",t.executor().agentId()))
                .thenReturn(new AgentTaskMemberEntity().setMemberRole(t.slot().equals("copy")?"coordinator":"worker").setMemberStatus("working").setVersion(1L));
        when(members.insert(eq("0"),eq("client"),eq("buyer"),any())).thenReturn(1);
        when(members.updateByVersion(eq("0"),eq("client"),eq("buyer"),eq("task"),eq("b"),eq(1L),any())).thenReturn(1);
        when(signing.grant(eq(s),any(),eq(8L),anyString(),anyString(),anyLong())).thenReturn("team1_new");
        when(billing.reassign(eq(s.billing()),eq("payer"),eq(1L),eq(r.allocationDigest()),eq("quote"),anyString()))
                .thenReturn(new TeamBilling.Receipt("reserve",2,"c".repeat(64),160,TeamBilling.State.HELD,null));
        service=new TeamReplacement(authority,policy,store,plans,candidates,materials,signing,ops,graph,work,members,grants,db);
    }
    @Test void projectedTeamDenialDoesNotSupersedeOrReassign() {
        var preview=service.post(s,"payer","SWAP_PREVIEW","preview-ready-001",request("c"));
        var confirm=new HashMap<>(request("c")); confirm.remove("targets");
        confirm.put("changeId",preview.get("changeId")); confirm.put("changeDigest",preview.get("changeDigest"));
        for (var denial:List.of(Eligibility.NOT_ELIGIBLE,Eligibility.BUDGET_EXCEEDED)) {
            doReturn(denial).when(nativePort).eligibility(any(),eq("merge"));
            assertEquals(denial.name(),assertThrows(TeamFailure.class,()->service.post(s,"payer","SWAP_CONFIRM","confirm-ready-001",confirm)).code());
            assertEquals(denial.name(),assertThrows(TeamFailure.class,()->service.automatic(c,List.of("shots"))).code());
            assertNull(store.operation(s,"payer","SWAP_CONFIRM","confirm-ready-001"));
            assertEquals(c.run(),store.run(s));
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM probe",Integer.class));
        }
        verifyNoInteractions(graph,grants);
        verify(billing,never()).reassign(any(),anyString(),anyLong(),anyString(),anyString(),anyString());
    }
    @Test void priceRefusalRollsBackPublishedProbeThenAuthorizedSwapRebindsSameLead() {
        price=58;
        assertThrows(TeamFailure.class,()->service.automatic(c,List.of("shots")));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM probe",Integer.class));
        verifyNoInteractions(graph,grants);
        price=59; assertTrue(service.automatic(c,List.of("shots")));
        var next=store.run(s); assertEquals(2,next.generation()); assertEquals(8,next.assignmentRevision());
        assertEquals(2,next.allocationRevision()); assertEquals("reserve",next.reserveTransactionId());
        assertFalse(next.initialized()); assertFalse(next.replacementEnabled());
        assertEquals(1,next.changes());
        assertEquals(1,store.due("0","client",TeamWakeups.Kind.INIT,1,System.currentTimeMillis()).size());
        verify(billing).quoteBest(any(),anyString(),anyString(),anyList(),anyLong(),anyLong());
        verify(billing,times(2)).quoteReplacement(eq(s.billing()),eq("payer"),eq("campaign:1"),anyString(),anyList(),anyLong(),
                eq(1L),eq(c.run().allocationDigest()));
        var order=inOrder(graph,grants,billing);
        order.verify(graph).replaceGraph(eq(c),any(),eq(List.of("shots")));
        order.verify(grants).supersedeActiveForTask(anyString(),anyString(),anyString(),anyString(),anyLong());
        order.verify(billing).reassign(any(),anyString(),eq(1L),anyString(),anyString(),anyString());
    }
    private Map<String,Object> request(String agent) {
        return Map.of("planId",c.run().planId(),"generation","1","controlVersion","2","assignmentRevision","7",
                "targets",List.of(Map.of("slot","story","agentId",agent)));
    }
    private void stalePreview(String key) {
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->ops.lookup(s,"payer","SWAP_PREVIEW",key)).code());
        assertEquals("PLAN_STALE",assertThrows(TeamFailure.class,()->service.post(s,"payer","SWAP_PREVIEW",key,request("c"))).code());
    }
    @Test void swapPreviewExpiresAndCannotReviveAfterPauseAndResume() {
        String key="preview-000000001";
        var m=request("c"); var preview=service.post(s,"payer","SWAP_PREVIEW",key,m);
        var original=store.operation(s,"payer","SWAP_PREVIEW",key);
        var guard=TeamJson.object(original.guard());
        var expired=new HashMap<>(preview); expired.put("expiresAtMs","1");
        ops.post(s,"payer","SWAP_PREVIEW","expired-000000001",m,(root,id)->new TeamOperations.Result(expired,guard));
        stalePreview("expired-000000001");
        var legacy=new HashMap<>(guard); legacy.remove("run");
        ops.post(s,"payer","SWAP_PREVIEW","legacy-0000000001",m,(root,id)->new TeamOperations.Result(preview,legacy));
        stalePreview("legacy-0000000001");
        assertEquals(preview,ops.lookup(s,"payer","SWAP_PREVIEW",key));
        var paused=c.run().controls(true,true,true,"FAILED",0);
        tx.executeWithoutResult(status->store.advance(s,c.run().eventVersion(),paused));
        stalePreview(key);
        tx.executeWithoutResult(status->store.advance(s,paused.eventVersion(),paused.controls(false,true,true,"FAILED",0)));
        stalePreview(key);
        verify(billing).quoteReplacement(any(),anyString(),anyString(),anyString(),anyList(),anyLong(),anyLong(),anyString());
        verifyNoInteractions(graph,grants);
    }
    @Test void priceChangesRequireNewOrderInEitherDirection() {
        for (int amount:List.of(58,60)) {
            price=amount;
            var m=request("c"); var p=service.post(s,"payer","SWAP_PREVIEW","preview-price-000"+amount,m);
            assertEquals("NEW_ORDER_REQUIRED",p.get("disposition")); assertEquals(Integer.toString(101+amount),p.get("totalWen"));
            var confirm=new HashMap<>(m); confirm.remove("targets"); confirm.put("changeId",p.get("changeId")); confirm.put("changeDigest",p.get("changeDigest"));
            assertEquals("REPLACEMENT_BLOCKED",assertThrows(TeamFailure.class,()->service.post(s,"payer","SWAP_CONFIRM","confirm-price-000"+amount,confirm)).code());
            assertEquals("REPLACEMENT_BLOCKED",assertThrows(TeamFailure.class,()->service.automatic(c,List.of("shots"))).code());
            assertEquals(c.run(),store.run(s));
        }
        assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM probe",Integer.class));
        verify(billing,never()).reassign(any(),anyString(),anyLong(),anyString(),anyString(),anyString());
        verifyNoInteractions(graph,grants);
    }
    @Test void unlistedReplacementShowsExactAccessWithoutGrantingIt() {
        var pick=new TeamCandidates.Pick("story","d");
        when(candidates.pool(eq(s),any(),eq(List.of(pick)),eq(0),eq(true))).thenReturn(new TeamCandidates.Pool(
                Map.of(pick,new TeamCandidates.Ranked(actor("story","d",4),9,0)),false));
        var p=service.post(s,"payer","SWAP_PREVIEW","preview-000000001",request("d"));
        assertEquals("CONFIRMABLE",p.get("disposition"));
        assertEquals(List.of(Map.of("slot","story","agentId","d","refId","file","version","1","action","READ")),p.get("accessChanges"));
        assertEquals(c.run(),store.run(s)); verifyNoInteractions(graph,grants);
        verify(billing,never()).reassign(any(),anyString(),anyLong(),anyString(),anyString(),anyString());
    }
    @Test void currentChangeLimitBlocksManualAndAutomaticBeforePricing() {
        when(policy.newOrder(s)).thenReturn(new TeamPolicy.Rules("r","fee",3,2,50,0,600,List.of(2),List.of("campaign:1"),true));
        assertEquals("REPLACEMENT_BLOCKED",assertThrows(TeamFailure.class,()->service.post(s,"payer","SWAP_PREVIEW","preview-000000001",request("c"))).code());
        assertEquals("REPLACEMENT_BLOCKED",assertThrows(TeamFailure.class,()->service.automatic(c,List.of("shots"))).code());
        verify(billing,never()).quoteReplacement(any(),anyString(),anyString(),anyString(),anyList(),anyLong(),anyLong(),anyString());
        assertEquals(c.run(),store.run(s)); verifyNoInteractions(graph,grants);
    }
    @Test void ownerConfirmsOnlyOriginalDigestAndCanLookUpLostResponse() {
        var m=request("c");
        assertThrows(TeamFailure.class,()->service.post(s,"another","SWAP_PREVIEW","preview-000000001",m));
        var p=service.post(s,"payer","SWAP_PREVIEW","preview-000000001",m);
        assertEquals(p,ops.lookup(s,"payer","SWAP_PREVIEW","preview-000000001"));
        assertEquals(p,service.post(s,"payer","SWAP_PREVIEW","preview-000000001",m));
        verify(billing,never()).previewAvailable(any(),any(),any(),any());
        verify(billing).quoteReplacement(any(),anyString(),anyString(),anyString(),anyList(),anyLong(),anyLong(),anyString());
        var confirm=new HashMap<>(m); confirm.remove("targets"); confirm.put("changeId",p.get("changeId"));
        confirm.put("changeDigest","0".repeat(64));
        assertThrows(TeamFailure.class,()->service.post(s,"payer","SWAP_CONFIRM","confirm-000000001",confirm));
        verifyNoInteractions(graph,grants);
        confirm.put("changeDigest",p.get("changeDigest"));
        var receipt=service.post(s,"payer","SWAP_CONFIRM","confirm-000000001",confirm);
        assertEquals("2",receipt.get("allocationRevision")); assertEquals("COMMITTED",receipt.get("state"));
        stalePreview("preview-000000001");
        assertEquals(receipt,ops.lookup(s,"payer","SWAP_CONFIRM","confirm-000000001"));
        assertEquals(receipt,service.post(s,"payer","SWAP_CONFIRM","confirm-000000001",confirm));
        assertEquals(1,store.run(s).changes());
        verify(billing,times(1)).reassign(any(),anyString(),eq(1L),anyString(),anyString(),anyString());
    }
    @Test void previewCannotCommitAfterHistoricalContributionOrUnknownExecution() {
        var m=request("c");
        var p=service.post(s,"payer","SWAP_PREVIEW","preview-000000001",m);
        assertEquals("CONFIRMABLE",p.get("disposition")); verifyNoInteractions(graph,grants);
        var confirm=new HashMap<>(m); confirm.remove("targets"); confirm.put("changeId",p.get("changeId")); confirm.put("changeDigest",p.get("changeDigest"));
        db.update("UPDATE agent_team_attempt SET active=1,phase='RECONCILING'");
        assertThrows(TeamFailure.class,()->service.post(s,"payer","SWAP_CONFIRM","confirm-000000001",confirm));
        db.update("UPDATE agent_team_attempt SET active=0,phase='FAILED'");
        tx.executeWithoutResult(status->store.ref(s,0,new NodeRef("shots","previous","1",0)));
        assertThrows(TeamFailure.class,()->service.post(s,"payer","SWAP_CONFIRM","confirm-000000001",confirm));
        assertEquals("MANUAL_REVIEW",service.post(s,"payer","SWAP_PREVIEW","preview-000000002",m).get("disposition"));
        verifyNoInteractions(graph,grants);
    }
}
