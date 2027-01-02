package cn.jia.agent.service.impl.team.nativeexec;

import cn.jia.agent.config.TeamPlanSchemaInitializer;
import cn.jia.agent.dao.*;
import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.security.*;
import cn.jia.agent.service.*;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.Eligibility;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.economy.task.TeamBilling;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.function.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static cn.jia.agent.service.impl.team.nativeexec.NativeWire.*;
import static cn.jia.agent.team.TeamJson.*;

class TeamNativeMySqlTest extends SkillManagementMySqlFixture {
    private static void stale(Runnable operation) {
        assertEquals("STALE_EXECUTION",assertThrows(TeamFailure.class,operation::run).code());
    }
    @Test void namedAndAutomaticAdmissionShareTheObservedDiscussionAndGreyPolicy() {
        var env=spy(new MockEnvironment());
        env.setActiveProfiles("grey");
        env.withProperty("cyf.security.fixed-tenant.enabled","true").withProperty("cyf.security.fixed-tenant.tenant-id","tenant")
                .withProperty("cyf.security.fixed-tenant.client-id","client").withProperty("economy.team.isolated-enabled","true")
                .withProperty("cyf.team.grey-task-ids","task").withProperty("cyf.team.native-isolated-enabled","true")
                .withProperty("cyf.team.native-max-cost-micros","1000").withProperty("cyf.team.supply.enabled","true");
        String list="cyf.team.grey-policy-agent-ids";
        env.setProperty(list,"other,actor");
        var auth=mock(AgentRuntimeAuthenticationService.class);var runtimes=mock(AgentRuntimeDao.class);
        var teams=mock(TeamStore.class);var runtime=mock(TaskDeliberationRuntimeLookup.class);
        var beans=new DefaultListableBeanFactory();beans.registerSingleton("usage",mock(TeamBilling.Usage.class));
        beans.registerSingleton("projection",(TeamExchange.Projection)(c,n)->List.of());
        var service=new TeamNativeService(mock(JdbcTemplate.class),null,teams,null,null,null,runtimes,auth,null,null,null,
                beans.getBeanProvider(TeamBilling.Usage.class),beans.getBeanProvider(TeamExchange.Projection.class),
                beans.getBeanProvider(NativeConversationWorkDiscovery.class),env);
        var s=new TeamScope("tenant","client","buyer","task");var actor=new Executor("tenant","client","vendor","actor",9L);
        var subject=new TaskDeliberationRuntimeLookup.Scope("tenant","client","vendor","actor");
        var proof=new AgentRuntimeAuthenticationService.Proof(new AgentRuntimeAuthentication.Scope("tenant","client","vendor","actor","boot"),
                "installation","host",2,"not-a-secret",5,1);
        String template="notice:1",route=TeamNativeService.routeDigest("installation","host");
        var target=new Target("base",actor,1,PROTOCOL,route,"name",false);
        when(teams.capability(eq(actor),eq(template),eq("base"),anyLong(),eq(false))).thenReturn(new TeamStore.Capability(PROTOCOL,route,false,1,1));
        when(runtimes.findInScope("tenant","client","actor")).thenReturn(new AgentRuntimeEntity().setAgentId("actor").setOwnerJiacn("vendor").setBindingId(9L));
        when(auth.currentRegisteredProof("tenant","client","actor")).thenReturn(proof);
        when(auth.currentChannelIdentity(proof)).thenReturn(new Object());
        var channel=mock(AgentRuntimeAuthenticationService.RecommendationChannel.class);
        when(channel.sessionId()).thenReturn("session");
        var identity=auth.currentChannelIdentity(proof);
        when(auth.matchesObservedChannel(eq(proof.scope()),same(identity),any())).thenAnswer(i->
                i.<Predicate<AgentRuntimeAuthenticationService.RecommendationChannel>>getArgument(2).test(channel));
        doAnswer(i->{
            assertEquals(Map.of("actor",9L),i.<Map<String,Long>>getArgument(2));
            i.<BiConsumer<AgentRuntimeAuthenticationService.Proof,AgentRuntimeAuthenticationService.RecommendationChannel>>getArgument(3).accept(proof,channel);
            return null;
        }).when(auth).observeBoundChannels(eq("tenant"),eq("client"),anyMap(),any());
        var all=new HashMap<String,Executor>();all.put("actor",actor);
        for (int i=0;i<130;i++) all.put("extra"+i,new Executor("tenant","client","other","extra"+i,100L+i));
        when(runtime.ready(subject)).thenReturn(true);
        service.commands(proof,template);
        assertFalse(service.ready(s,template,target,runtime));
        assertTrue(service.discover(s,template,all,runtime).isEmpty());
        when(runtime.readyForRecommendation(subject,"session",channel)).thenReturn(true);
        assertTrue(service.ready(s,template,target,runtime));
        var signing=service.observe(s,template,target,runtime);
        clearInvocations(teams,runtimes,auth);
        assertTrue(signing.getAsBoolean());
        verifyNoInteractions(teams,runtimes);
        verify(auth,never()).currentRegisteredProof(anyString(),anyString(),anyString());
        clearInvocations(env);
        var observed=service.discover(s,template,all,runtime).get(actor);
        assertTrue(observed.matches().test(target));
        assertTrue(observed.current().getAsBoolean());
        when(runtime.readyForRecommendation(subject,"session",channel)).thenReturn(false);
        assertFalse(observed.current().getAsBoolean());
        assertFalse(signing.getAsBoolean());
        when(runtime.readyForRecommendation(subject,"session",channel)).thenReturn(true);
        assertTrue(observed.current().getAsBoolean());
        verify(env,times(1)).getProperty(list,"");
        // A new registration can become ready with identical public IDs; it cannot finish the old confirmation.
        var replacement=new Object();
        when(auth.currentChannelIdentity(proof)).thenReturn(replacement);
        doReturn(false).when(auth).matchesObservedChannel(eq(proof.scope()),same(identity),any());
        when(auth.matchesObservedChannel(eq(proof.scope()),same(replacement),any())).thenAnswer(i->
                i.<Predicate<AgentRuntimeAuthenticationService.RecommendationChannel>>getArgument(2).test(channel));
        service.commands(proof,template);
        assertTrue(service.ready(s,template,target,runtime));
        assertFalse(signing.getAsBoolean());
        assertFalse(observed.current().getAsBoolean());
        var renewed=service.observe(s,template,target,runtime);
        assertTrue(renewed.getAsBoolean());
        env.setProperty(list,"other, actor");
        assertFalse(service.ready(s,template,target,runtime));
        assertTrue(service.discover(s,template,all,runtime).isEmpty());
        env.setProperty(list,"actor");
        service.commands(proof,null);
        assertFalse(renewed.getAsBoolean());
        assertFalse(observed.current().getAsBoolean());
        assertFalse(signing.getAsBoolean());
        assertFalse(service.ready(s,template,target,runtime));
        assertTrue(service.discover(s,template,all,runtime).isEmpty());
    }
    @Test void realInboxSingleConsumptionAndSeal() throws Exception {
        admin.execute("CREATE DATABASE native_test"); var ds=source("native_test"); var db=new JdbcTemplate(ds);
        new TeamPlanSchemaInitializer(db).afterPropertiesSet();
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        var auth=mock(AgentRuntimeAuthenticationService.class); var authority=mock(TeamAuthority.class);
        var work=mock(AgentTaskWorkItemDao.class); var members=mock(AgentTaskMemberDao.class);
        var teams=mock(TeamStore.class); var usage=mock(TeamBilling.Usage.class);
        var workspace=mock(PersonalWorkspaceDao.class); var storage=mock(PersonalWorkspaceStorage.class);
        var executions=mock(PersonalWorkspaceExecutionDao.class); var runtimes=mock(AgentRuntimeDao.class);
        var beans=new DefaultListableBeanFactory(); beans.registerSingleton("usage",usage);
        beans.registerSingleton("projection",(TeamExchange.Projection)(c,n)->List.of());
        var env=new MockEnvironment().withProperty("cyf.team.native-isolated-enabled","true").withProperty("cyf.team.dispatch-enabled","true")
                .withProperty("cyf.team.native-max-cost-micros","1000");
        var service=new TeamNativeService(db,authority,teams,work,members,mock(AgentTaskMetaDao.class),runtimes,auth,workspace,storage,executions,
                beans.getBeanProvider(TeamBilling.Usage.class),beans.getBeanProvider(TeamExchange.Projection.class),
                beans.getBeanProvider(NativeConversationWorkDiscovery.class),env);
        var s=new TeamScope("tenant","client","buyer","task"); var actor=new Executor("tenant","client","vendor","actor",9L);
        String route=TeamNativeService.routeDigest("installation","host");
        var target=new Target("base",actor,1,PROTOCOL,route,"name",false);
        var proof=new AgentRuntimeAuthenticationService.Proof(new AgentRuntimeAuthentication.Scope("tenant","client","vendor","actor","boot"),
                "installation","host",2,"not-a-secret",5,1);
        byte[] bytes="14:00".getBytes(UTF_8); var source=new TeamPlan.Source("base","file","1",hash(bytes),bytes.length);
        var plan=new TeamPlan("plan-1","notice:1",1,List.of(),List.of(source),List.of(new TeamPlan.Node("base","base","WORK",List.of("base"),List.of(),List.of("card"))));
        var frozen=new Frozen("plan","digest",plan,"MANUAL","policy","payer",1,1,"req","cat","binding","authority",Map.of(),List.of(target),List.of(),null,"");
        var run=new Run("plan",1,1,"grant",1,1,1,false,true,false,0,1,"reserve",1,"allocation","HELD","",0);
        var current=new Current(s,run,frozen,List.of(new NodeRef("base","work","",0)));
        var root=new AgentTaskMetaEntity().setRewardStatus("running");
        when(authority.locked(eq(s),any())).thenAnswer(i->tx.execute(status->i.<BiFunction<AgentTaskMetaEntity,Current,Object>>getArgument(1).apply(root,current)));
        when(authority.requireTarget(eq(s),eq("plan"),eq(1L),eq("base"),eq("work"),eq(actor),anyBoolean())).thenReturn(target);
        when(teams.capability(eq(actor),eq("notice:1"),eq("base"),anyLong(),anyBoolean())).thenReturn(new TeamStore.Capability(PROTOCOL,route,false,1,1));
        when(auth.withFence(eq(proof),eq(false),any())).thenAnswer(i->i.<Supplier<Object>>getArgument(2).get());
        when(runtimes.findInScope("tenant","client","actor")).thenReturn(new AgentRuntimeEntity().setAgentId("actor").setOwnerJiacn("vendor").setBindingId(9L));
        when(auth.currentChannelIdentity(any())).thenReturn(new Object());
        var otherInstall=new AgentRuntimeAuthenticationService.Proof(proof.scope(),"other","host",2,"not-a-secret",5,1);
        when(auth.currentRegisteredProof("tenant","client","actor")).thenReturn(otherInstall);
        service.commands(otherInstall,"notice:1");
        assertFalse(service.available(s,plan.template(),target));
        var previous=new AgentRuntimeAuthenticationService.Proof(proof.scope(),"installation","host",1,"not-a-secret",5,1);
        when(auth.currentRegisteredProof("tenant","client","actor")).thenReturn(previous);
        service.commands(previous,"notice:1");
        assertTrue(service.available(s,plan.template(),target));
        when(auth.currentRegisteredProof("tenant","client","actor")).thenReturn(proof);
        assertFalse(service.available(s,plan.template(),target));
        assertEquals(Eligibility.NOT_ELIGIBLE,service.eligibility(current,"base"));
        service.commands(proof,"notice:1 campaign:1 campaign-trio:1");
        assertTrue(service.available(s,plan.template(),target));
        when(auth.currentChannelIdentity(proof)).thenReturn(null);
        assertFalse(service.available(s,plan.template(),target));
        assertTrue(service.commands(proof,"notice:1").isEmpty());
        when(auth.currentChannelIdentity(proof)).thenReturn(new Object());
        assertFalse(service.available(s,plan.template(),target));
        assertEquals(Eligibility.NOT_ELIGIBLE,service.eligibility(current,"base"));
        service.commands(proof,"notice:1 campaign:1 campaign-trio:1");
        assertTrue(service.available(s,plan.template(),target));
        env.setProperty("cyf.team.native-promotion","true");
        when(teams.capability(eq(actor),eq("campaign:1"),eq("base"),anyLong(),anyBoolean())).thenReturn(new TeamStore.Capability(PROTOCOL,route,false,1,1));
        assertTrue(service.available(s,"campaign:1",target));
        service.commands(proof,"notice:1");
        assertFalse(service.available(s,"campaign:1",target));
        assertTrue(service.available(s,plan.template(),target));
        assertFalse(service.available(new TeamScope("other","client","buyer","task"),plan.template(),target));
        verifyNoInteractions(usage);
        when(usage.headroom(s.billing(),false,1000L)).thenReturn(TeamBilling.Usage.Headroom.UNAVAILABLE,
                TeamBilling.Usage.Headroom.EXCEEDED,TeamBilling.Usage.Headroom.AVAILABLE);
        assertEquals(Eligibility.NOT_ELIGIBLE,service.eligibility(current,"base"));
        assertEquals(Eligibility.BUDGET_EXCEEDED,service.eligibility(current,"base"));
        when(usage.consume(s.billing(),"execution")).thenReturn(true);
        env.setActiveProfiles("grey");
        env.withProperty("cyf.security.fixed-tenant.enabled","true").withProperty("cyf.security.fixed-tenant.tenant-id","tenant")
                .withProperty("cyf.security.fixed-tenant.client-id","client").withProperty("economy.team.isolated-enabled","true")
                .withProperty("cyf.team.grey-task-ids","task").withProperty("cyf.team.grey-policy-agent-ids","other,actor");
        assertFalse(service.available(s,plan.template(),target),"grey supply is closed by default");
        assertFalse(service.available(new TeamScope("tenant","client","vendor","task"),plan.template(),target));
        assertEquals(Eligibility.READY,service.eligibility(current,"base"),"signed execution does not need new supply");
        env.setProperty("cyf.team.supply.enabled","true");
        assertTrue(service.available(s,plan.template(),target));
        env.setProperty("cyf.team.grey-policy-agent-ids","actor2, actor");
        assertFalse(service.available(s,plan.template(),target));
        assertTrue(service.available(new TeamScope("tenant","client","vendor","task"),plan.template(),target));
        assertEquals(Eligibility.READY,service.eligibility(current,"base"));
        when(workspace.findVersion("tenant","client","buyer","file",1)).thenReturn(new PersonalWorkspaceVersionEntity().setStorageUri("private")
                .setContentMimeType("text/plain").setContentHash(hash(bytes)).setByteLength((long)bytes.length));
        var stored=new PersonalWorkspaceStorage.StoredContent(bytes,hash(bytes),bytes.length,"text/plain");
        when(storage.read(any(),eq("private"),eq(hash(bytes)),eq((long)bytes.length),eq("text/plain")))
                .thenAnswer(i->{
                    // The session loses its template after authorization but before bytes can leave storage.
                    assertTrue(service.commands(proof,null).isEmpty());
                    return stored;
                }).thenReturn(stored);
        long until=System.currentTimeMillis()+60000;
        var w=new AgentTaskWorkItemEntity().setStatus("claimed").setAttemptCount(1).setVersion(3L).setLeaseToken("tl_private").setLeaseUntil(until).setAssigneeAgentId("actor");
        when(work.findByTaskAndWorkItemId("tenant","client","buyer","task","work")).thenReturn(w);
        when(members.findByTaskAndAgentForUpdate("tenant","client","buyer","task","actor")).thenReturn(new AgentTaskMemberEntity().setMemberStatus("working"));
        when(work.updateActiveLeaseByVersion(anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),anyString(),anyLong(),anyLong(),anyLong(),any()))
                .thenAnswer(i->{ var d=i.<AgentTaskWorkItemDTO>getArgument(11); w.setLeaseUntil(d.getLeaseUntil()).setStatus(d.getStatus()).setVersion(w.getVersion()+1); return 1; });
        var promo=new TeamScope("tenant","client","buyer","promo");
        tx.executeWithoutResult(st->{
            inboxPlan(db,s,run,plan.template());
            inboxPlan(db,promo,run,"campaign:1");
        });
        // Use an existing fixture row as the shared lock. The contender has
        // already observed an empty snapshot when the first claimant writes.
        var lock=new TeamStore(db);
        var contender=new TransactionTemplate(tx.getTransactionManager());
        contender.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        for (boolean rollback:List.of(true,false)) {
            var observed=new CountDownLatch(1);
            var waiting=new FutureTask<>(()->contender.execute(st->{
                assertFalse(service.busy(actor));
                observed.countDown();
                assertEquals(run,lock.run(promo));
                return service.busy(actor);
            }));
            try (var pool=Executors.newSingleThreadExecutor()) {
                tx.executeWithoutResult(st->{
                    assertEquals(run,lock.run(promo));
                    pool.execute(waiting);
                    assertDoesNotThrow(()->{ assertTrue(observed.await(10,TimeUnit.SECONDS)); });
                    service.enqueue(current,new DispatchPorts.Claim("base","work",1,"execution","run",until));
                    assertTrue(service.busy(actor));
                    if (rollback) st.setRollbackOnly();
                });
                assertEquals(!rollback,waiting.get(10,TimeUnit.SECONDS));
            }
        }
        tx.executeWithoutResult(st->{
            assertTrue(service.busy(new Executor("tenant","client","other-owner","actor",10L)));
            assertFalse(service.busy(new Executor("tenant","client","vendor","Actor",9L)));
            assertFalse(service.busy(new Executor("other","client","vendor","actor",9L)));
            assertFalse(service.busy(new Executor("tenant","other","vendor","actor",9L)));
        });
        // An older full page for the same actor must not hide the notice after a template downgrade.
        String promoBinding=canonical(Map.of("child",Map.of("actor",actor,"plan",run.planId())));
        for (int i=0;i<16;i++) db.update("""
                INSERT INTO agent_team_attempt (tenant_id,client_id,owner_jiacn,task_id,work_item_id,attempt_no,execution_id,
                    run_id,generation,node_id,phase,active,version,binding_json,evidence_json,next_wake_at)
                VALUES ('tenant','client','buyer','promo',?,1,?,'run',1,'base','CLAIMED',1,1,?,'{}',?)
                ""","work-"+i,"promo-"+i,promoBinding,until-1000);
        var inbox=new NativeAttempts(db);
        var notice=Set.of("notice:1");
        assertTrue(inbox.inbox("tenant","client","actor","buyer",notice).isEmpty());
        var full=inbox.inbox("tenant","client","actor","vendor",Set.of("notice:1","campaign:1","campaign-trio:1"));
        assertEquals(16,full.size());
        assertTrue(full.stream().allMatch(h->promo.equals(h.scope())));
        assertEquals(List.of(new NativeAttempts.Hint(s,"execution","run")),inbox.inbox("tenant","client","actor","vendor",notice));
        assertTrue(service.commands(proof,"notice:1  campaign:1 campaign-trio:1").isEmpty());
        assertEquals(Eligibility.NOT_ELIGIBLE,service.eligibility(current,"base"));
        assertEquals(1,service.commands(proof,"notice:1").size());
        assertEquals(Eligibility.READY,service.eligibility(current,"base"));
        when(auth.currentChannelIdentity(proof)).thenReturn(new Object());
        assertEquals(Eligibility.NOT_ELIGIBLE,service.eligibility(current,"base"));
        var cmd=service.commands(proof,"notice:1").getFirst();
        BiFunction<String,Map<String,Object>,Map<String,Object>> call=(a,m)->map(service.post(proof,"execution","run",a,"",m));
        var claim=Map.<String,Object>of("commandId",cmd.get("commandId"),"messageId",cmd.get("messageId"));
        assertTrue(service.commands(proof,null).isEmpty());
        assertThrows(TeamFailure.class,()->call.apply("lease",claim));
        assertEquals(cmd,service.commands(proof,"notice:1").getFirst());
        // Retire the synthetic old page before observing this attempt's capacity transitions.
        assertEquals(16,db.update("UPDATE agent_team_attempt SET active=0 WHERE tenant_id='tenant' AND client_id='client' AND owner_jiacn='buyer' AND task_id='promo'"));
        var lease=call.apply("lease",claim);
        tx.executeWithoutResult(st->assertTrue(service.busy(actor)));
        Map<String,Object> fence=Map.of("version",lease.get("version"),"token",lease.get("token"));
        stale(()->call.apply("lease",claim));
        assertTrue(service.commands(proof,null).isEmpty());
        for (String op:List.of("context","inputs","renew")) stale(()->call.apply(op,fence));
        stale(()->service.content(proof,"execution","run","base",fence));
        verifyNoInteractions(storage);
        assertTrue(service.commands(proof,"notice:1").isEmpty()); call.apply("renew",fence);
        var ctx=call.apply("context",fence); var binding=Map.of("bindingDigest",ctx.get("bindingDigest"),"nativeEpoch",ctx.get("nativeEpoch"),"workEpoch",ctx.get("workEpoch"));
        var admission=new HashMap<>(binding); admission.put("fence",fence); admission.put("inputDigest",ctx.get("inputDigest")); admission.put("mountedRefs",ctx.get("inputManifest"));
        assertThrows(TeamFailure.class,()->call.apply("admission",admission));
        stale(()->service.content(proof,"execution","run","base",fence));
        assertNull(service.verifiedRoute(actor,plan.template()));
        // Failure reporting still works, but an outer rollback must not close the lease.
        tx.executeWithoutResult(status->{
            service.post(proof,"execution","run","failure","",Map.of("fence",fence,"code","AGENT_DELIVERY_FAILED"));
            assertEquals("REJECTED",call.apply("receipt",binding).get("disposition"));
            status.setRollbackOnly();
        });
        assertEquals("RECONCILING",call.apply("receipt",binding).get("disposition"));
        assertTrue(service.commands(proof,"notice:1").isEmpty());
        // Restoring readiness cannot retroactively count the interrupted download as delivered.
        stale(()->call.apply("admission",admission));
        verify(usage,never()).reserve(any(),anyString(),anyBoolean(),anyLong());
        assertArrayEquals(bytes,service.content(proof,"execution","run","base",fence));
        var permit=call.apply("admission",admission); var consume=new HashMap<>(binding); consume.put("fence",fence); consume.put("admissionId",permit.get("admissionId"));
        assertTrue(service.commands(proof,null).isEmpty());
        stale(()->call.apply("consume",consume));
        assertEquals("RESERVED",call.apply("receipt",binding).get("disposition"));
        verify(usage,never()).consume(any(),anyString());
        // Reconciliation must distinguish loss of the template from a failed attempt.
        // Roll the outer transaction back to exercise the opposite (consume-first) outcome too.
        tx.executeWithoutResult(status->{
            service.reconcile(current,"execution");
            var withdrawn=inbox.lock(s,"execution");
            assertFalse(service.busy(actor));
            assertEquals("WITHDRAWN",withdrawn.phase());assertEquals("",withdrawn.binding().tokenHash);
            assertEquals("REJECTED",call.apply("receipt",binding).get("disposition"));
            assertTrue(service.commands(proof,"notice:1").isEmpty());
            stale(()->call.apply("consume",consume));
            verify(usage).reconcile(s.billing(),"execution",0,true);
            verify(usage,never()).consume(any(),anyString());
            status.setRollbackOnly();
        });
        tx.executeWithoutResult(st->assertTrue(service.busy(actor)));
        assertEquals("RESERVED",call.apply("receipt",binding).get("disposition"));
        assertTrue(service.commands(proof,"notice:1").isEmpty());
        for (String epoch:List.of("workEpoch","nativeEpoch")) {
            var changed=new HashMap<>(consume); changed.put(epoch,"0");
            stale(()->call.apply("consume",changed));
        }
        assertEquals("STARTED",call.apply("consume",consume).get("disposition"));
        tx.executeWithoutResult(st->assertTrue(service.busy(actor)));
        assertTrue(service.commands(proof,null).isEmpty());
        assertEquals(Eligibility.NOT_ELIGIBLE,service.eligibility(current,"base"));
        tx.executeWithoutResult(status->service.reconcile(current,"execution"));
        verify(usage,times(1)).reconcile(s.billing(),"execution",0,true);
        assertThrows(TeamFailure.class,()->call.apply("consume",consume)); verify(usage).consume(s.billing(),"execution");
        verify(executions).appendMember(any(),isNull());
        assertEquals("STARTED",call.apply("receipt",binding).get("disposition"));
        tx.executeWithoutResult(st->{
            inbox.save(inbox.lock(s,"execution"),"RECONCILING",true,0);
            assertTrue(service.busy(actor));
            st.setRollbackOnly();
        });
        var b=new NativeAttempts.Binding(); b.digest=(String)ctx.get("bindingDigest"); b.admission=(String)permit.get("admissionId");
        var artifacts=new ArrayList<Map<String,String>>();
        BiConsumer<String,String> upload=(name,text)->{
            byte[] file=text.getBytes(UTF_8); String id=outputId(b,name);
            service.upload(proof,"execution","run",id,fence,name,"application/json",file,hash(file));
            artifacts.add(Map.of("outputId",id,"sha256",hash(file),"byteLength",""+file.length));
        };
        upload.accept("card.json",canonical(List.of(Map.of("fieldId","time","refId","base","kind","BASE","startByte",0,"endByte",5,"value","14:00"))));
        var output=new HashMap<>(artifacts.getFirst()); output.put("port","card");
        upload.accept(EVIDENCE,canonical(Map.of("outputs",List.of(output),"bindingDigest",b.digest,"inputDigest",ctx.get("inputDigest"),
                "decisionDigest",ctx.get("decisionDigest"),"admissionId",b.admission,"usedRefs",ctx.get("inputManifest"),
                "fieldMap",List.of(Map.of("fieldId","time","sourceRefIds",List.of("base"),"reason","base","decision","KEEP")))));
        var receipts=List.of(Map.of("inputRef","base","carrier","local-file","delivery","DELIVERED","sha256",hash(bytes)));
        var commit=new HashMap<String,Object>(); commit.put("fence",fence); commit.put("data",null); commit.put("snapshotSha256",ctx.get("inputDigest"));
        commit.put("artifacts",artifacts); commit.put("inputReceipts",receipts); commit.put("effectDependencies",List.of());
        Object staged=service.post(proof,"execution","run","commit",manifest(artifacts,receipts),commit);
        assertEquals(staged,service.post(proof,"execution","run","commit",manifest(artifacts,receipts),commit));
        var different=new HashMap<>(commit); different.put("snapshotSha256",hash("different".getBytes(UTF_8)));
        stale(()->service.post(proof,"execution","run","commit",manifest(artifacts,receipts),different));
        assertEquals(staged,call.apply("receipt",binding));
        tx.executeWithoutResult(st->{
            assertEquals(map(staged).get("receiptId"),service.sealed(current,"execution").receiptId());
            assertFalse(service.busy(actor));
            service.cancel(current); assertTrue(new NativeAttempts(db).active(s).isEmpty());
        });
        verify(usage).staged(s.billing(),"execution");
        verify(usage,never()).reconcile(eq(s.billing()),eq("execution"),anyLong(),eq(false));
        assertThrows(TeamFailure.class,()->call.apply("renew",fence));
    }
    private static void inboxPlan(JdbcTemplate db,TeamScope scope,Run run,String template) {
        new TeamStore(db).start(scope,run);
        db.update("""
                INSERT INTO agent_team_plan (tenant_id,client_id,owner_jiacn,task_id,plan_id,plan_digest,frozen_json,quote_id,expires_at,created_at)
                VALUES (?,?,?,?,?,'digest',?,'quote',1,0)
                """,scope.tenantId(),scope.clientId(),scope.ownerJiacn(),scope.taskId(),run.planId(),canonical(Map.of("plan",Map.of("template",template))));
    }
}
