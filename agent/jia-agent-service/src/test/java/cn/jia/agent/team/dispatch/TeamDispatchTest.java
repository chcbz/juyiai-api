package cn.jia.agent.service.impl.team.dispatch;

import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.entity.*;
import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchPorts.*;
import cn.jia.agent.service.impl.team.dispatch.DispatchStore.*;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamState.*;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.*;
import java.util.*;
import java.util.function.BiFunction;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic authority/transaction boundary. Real graph, routing, claim and generation policies. */
class TeamDispatchTest {
    private final TeamScope s=new TeamScope("0","client","buyer","task");
    private final Run run=new Run("plan",1,3,"team1_grant",1,2,8,false,true,true,0,1,"hold",1,"digest","HELD","",0);
    private final TeamAuthority authority=mock(TeamAuthority.class);
    private final TeamPolicy policy=mock(TeamPolicy.class);
    private final DispatchStore rows=mock(DispatchStore.class);
    private final DispatchWork work=mock(DispatchWork.class);
    private final TeamStore store=mock(TeamStore.class);
    private final Native gateway=mock(Native.class);
    private final Close close=mock(Close.class);
    private final TeamDispatchPump pump=new TeamDispatchPump(authority,policy,store,rows,work,60000);
    private final DefaultListableBeanFactory beans=new DefaultListableBeanFactory();
    private final TeamDispatch dispatch=new TeamDispatch(authority,policy,store,rows,work,mock(TeamCandidates.class),
            mock(TeamMaterials.class),beans.getBeanProvider(TeamDispatchJob.class));
    private final CronScheduleService cron=mock(CronScheduleService.class);
    private final TeamWakeups hints=mock(TeamWakeups.class);
    private final MockEnvironment env=new MockEnvironment().withProperty("cyf.team.dispatch-enabled","true");
    private final TeamDispatchJob job=new TeamDispatchJob(cron,new FixedTenantAdmissionPolicy("0","client"),
            hints,rows,pump,env,beans.getBeanProvider(SchedulingReadiness.class));
    private final Wake wake=new Wake(s,"plan",1,0);
    private final AgentTaskMetaEntity root=new AgentTaskMetaEntity().setRewardStatus("running");
    private final TeamPlan plan=TeamTemplates.resolve("campaign:1",List.of("shots","social")).compile(
            Map.of("copy","a","story","b"),List.of(new TeamPlan.Source("brief","file","1","a".repeat(64),10)),2);
    private final List<Target> targets=List.of(target("copy","a",1),target("story","b",2));
    private final Frozen frozen=new Frozen("plan","digest",plan,"MANUAL","policy","payer",1,1,"requirement","catalogue",
            "bindings","authority",Map.of(),targets,List.of(),null,"");
    private Current current;
    private DispatchGraph graph;
    private static Target target(String slot,String agent,long binding) {
        return new Target(slot,new Executor("0","client","owner-"+agent,agent,binding),1,"cap","route",agent,false);
    }
    @BeforeEach void init() {
        beans.registerSingleton("job",job);
        when(policy.dispatchEnabled()).thenAnswer(call->"true".equals(env.getProperty("cyf.team.dispatch-enabled")));
        when(policy.provider(Native.class)).thenReturn(gateway);
        when(policy.provider(Close.class)).thenReturn(close);
        when(gateway.eligibility(any(),anyString())).thenReturn(Eligibility.READY);
        when(store.ownerThread(s)).thenReturn("thread");
        doAnswer(call->{
            BiFunction<AgentTaskMetaEntity,Current,Object> locked=call.getArgument(1);
            return locked.apply(root,current);
        }).when(authority).locked(eq(s),any());
    }
    private void setup(String shots,String social,String merge,int size) {
        var status=Map.of("shots",shots,"social",social,"merge",merge);
        var history=new ArrayList<AgentTaskWorkItemEntity>();
        List<NodeRef> refs=new ArrayList<>();
        for (var n:plan.nodes()) {
            String id=n.nodeId(), state=status.get(id);
            refs.add(new NodeRef(id,"w-"+id,state.equals("completed")?"v1":"",0));
            var w=item("w-"+id,state).setAssigneeAgentId(frozen.target(n.slot()).executor().agentId())
                    .setDependencyJson(id.equals("merge")?"[\"w-shots\",\"w-social\"]":"[]");
            history.add(w);
        }
        for (int i=3;i<size;i++) history.add(item("old-"+i,"failed"));
        current=new Current(s,run,frozen,refs);
        graph=new DispatchGraph(current,history);
        when(work.graph(current)).thenReturn(graph);
    }
    private AgentTaskWorkItemEntity item(String id,String state) {
        var w=new AgentTaskWorkItemEntity().setWorkItemId(id).setOwnerJiacn("buyer").setTaskId("task").setStatus(state)
                .setVersion(1L).setRequiredItem(true).setWorkType(TeamState.WORK_TYPE).setAttemptCount(1).setMaxAttempts(3);
        w.setTenantId("0"); w.setClientId("client"); w.setUpdateTime(1L); return w;
    }
    @Test void independentSiblingStillRunsWhenFinalBlockedAndFirstFailed() {
        setup("failed","pending","pending",3);
        when(authority.pending(s,1)).thenReturn(Optional.of(new TeamAccess.Question("q","digest",List.of(),List.of("merge"))));
        assertEquals(List.of("social"),pump.prepare(wake).nodes());
        verify(work).unlock(eq(s),same(graph.items.get("social")),anyLong());
        verify(work,never()).status(any(),any(),anyString());
    }
    @Test void finalRequiresBothExactAdoptionsAndCurrentGeneration() {
        setup("completed","running","pending",3);
        when(rows.active(s)).thenReturn(List.of(new Attempt("social","w-social",1,"e","r",1,"RECONCILING",2,0)));
        assertTrue(pump.prepare(wake).nodes().isEmpty());
        assertEquals(TeamDispatchPump.ClaimResult.SKIPPED,pump.claim(new Wake(s,"plan",2,0),"merge"));
        verifyNoInteractions(gateway);
        when(rows.active(s)).thenReturn(List.of());
        setup("completed","completed","pending",3);
        assertEquals(List.of("merge"),pump.prepare(wake).nodes());
    }
    @Test void pendingFinalNeverUnlocksBeforeTheDecisionCheckSucceeds() {
        setup("completed","completed","pending",3);
        when(close.askIfNeeded(current)).thenThrow(TeamFailure.stale()).thenReturn(true,false);
        assertThrows(TeamFailure.class,()->pump.prepare(wake));
        assertTrue(pump.prepare(wake).nodes().isEmpty());
        when(authority.pending(s,1)).thenReturn(Optional.of(new TeamAccess.Question("q","digest",List.of(),List.of("merge"))));
        assertTrue(pump.prepare(wake).nodes().isEmpty());
        verify(close,times(2)).askIfNeeded(current);
        verify(work,never()).unlock(any(),any(),anyLong()); verifyNoInteractions(gateway);
        when(authority.pending(s,1)).thenReturn(Optional.empty());
        assertEquals(List.of("merge"),pump.prepare(wake).nodes());
        verify(work).unlock(eq(s),same(graph.items.get("merge")),anyLong());
    }
    @Test void wrongActorOfflineAndMissingAttemptCannotClaim() {
        setup("ready","pending","pending",3);
        var target=frozen.target("story");
        when(authority.requireTarget(s,"plan",1,"shots","w-shots",target.executor(),true))
                .thenReturn(frozen.target("copy"),target);
        assertThrows(TeamFailure.class,()->pump.claim(wake,"shots"));
        when(gateway.eligibility(current,"shots")).thenReturn(Eligibility.NOT_ELIGIBLE,Eligibility.BUDGET_EXCEEDED,Eligibility.READY);
        assertEquals(TeamDispatchPump.ClaimResult.SKIPPED,pump.claim(wake,"shots"));
        assertEquals(TeamDispatchPump.ClaimResult.SKIPPED,pump.claim(wake,"shots"));
        verify(gateway,never()).enqueue(any(),any());
        when(work.claim(eq(s),eq("shots"),any(),anyLong())).thenReturn(new Claim("shots","w-shots",2,"e","r",100));
        assertThrows(TeamFailure.class,()->pump.claim(wake,"shots"));
        verify(authority,never()).advance(any(),any(),any(),anyString(),anyString());
    }
    @Test void occupiedActorWaitsWithoutALeaseOrLossOfEligibility() {
        setup("ready","failed","pending",3);
        var target=frozen.target("story");
        when(authority.requireTarget(s,"plan",1,"shots","w-shots",target.executor(),true)).thenReturn(target);
        when(gateway.busy(target.executor())).thenReturn(true);
        when(rows.runs(eq("0"),eq("client"),anyLong(),eq(32))).thenReturn(List.of(wake));
        job.onApplicationEvent(null);
        job.executeScheduled(new ScheduledInvocation("0",new ScheduleKey("client",job.getName(),"cron:100",""),1));
        var order=inOrder(authority,gateway);
        order.verify(authority).requireTarget(s,"plan",1,"shots","w-shots",target.executor(),true);
        order.verify(gateway).busy(target.executor());
        verify(rows).schedule(eq(current),anyLong());
        verify(work,never()).claim(any(),anyString(),any(),anyLong());
        verify(gateway,never()).enqueue(any(),any());
        verify(authority,never()).advance(any(),any(),any(),anyString(),anyString());
    }
    @Test void siblingProgressDoesNotInvalidateAClaimButAnUnknownCallConsumesASlot() {
        setup("ready","running","pending",3);
        var target=frozen.target("story");
        var first=new Attempt("social","w-social",1,"other","r1",1,"RECONCILING",9,0);
        var second=new Attempt("shots","w-shots",2,"e","r",1,"CLAIMED",1,0);
        var claim=new Claim("shots","w-shots",2,"e","r",100);
        when(rows.active(s)).thenReturn(List.of(first)).thenReturn(List.of(first,second));
        when(authority.requireTarget(s,"plan",1,"shots","w-shots",target.executor(),true)).thenReturn(target);
        when(work.claim(eq(s),eq("shots"),any(),anyLong())).thenReturn(claim);
        assertEquals(TeamDispatchPump.ClaimResult.CLAIMED,pump.claim(wake,"shots"));
        verify(gateway).enqueue(current,claim);
        graph.items.get("shots").setStatus("claimed").setAttemptCount(2);
        assertEquals(TeamDispatchPump.ClaimResult.SKIPPED,pump.claim(wake,"shots"));
        verify(gateway,times(1)).enqueue(any(),any());
    }
    @Test void stagedCallbackCannotInventAdoptionOrConsumeAnotherGeneration() {
        setup("running","ready","pending",3);
        var due=new Due(s,"e",2,"STAGED",0);
        var attempt=new Attempt("shots","w-shots",1,"e","r",1,"STAGED",2,0);
        when(rows.active(s)).thenReturn(List.of(attempt));
        when(rows.outcome(s,attempt)).thenReturn("ADOPTED");
        var target=frozen.target("story");
        when(authority.requireTarget(s,"plan",1,"shots","w-shots",target.executor(),false)).thenReturn(target);
        assertThrows(TeamFailure.class,()->pump.reconcile(due));
        when(rows.active(s)).thenReturn(List.of(new Attempt("shots","w-shots",1,"e","r",2,"STAGED",2,0)));
        assertThrows(TeamFailure.class,()->pump.reconcile(due));
        verify(close,times(1)).consume(current,"e");
        verifyNoInteractions(gateway);
    }
    @Test void onlyProvenPreCallFailureCanRetryOnce() {
        setup("claimed","ready","pending",3);
        var due=new Due(s,"e",2,"NOT_STARTED",0);
        when(rows.active(s)).thenReturn(List.of(new Attempt("shots","w-shots",1,"e","r",1,"NOT_STARTED",2,0)));
        when(rows.alreadyRetried(s,"shots")).thenReturn(false,true);
        pump.reconcile(new Due(s,"e",1,"NOT_STARTED",0));
        verify(rows,never()).retire(any(),any());
        pump.reconcile(due); pump.reconcile(due);
        verify(work).finish(s,graph.items.get("shots"),"ready",false);
        verify(work).finish(s,graph.items.get("shots"),"failed",false);
    }
    @Test void withdrawnReservationKeepsOriginalActorEvenAfterTechnicalRetry() {
        setup("running","completed","pending",3);
        var item=graph.items.get("shots");item.setAttemptCount(2).setMaxAttempts(2);
        var withdrawn=new Attempt("shots","w-shots",2,"e","r",1,"WITHDRAWN",4,0);
        when(rows.active(s)).thenReturn(List.of(withdrawn));
        pump.reconcile(new Due(s,"e",4,"WITHDRAWN",0));
        verify(rows).retire(s,withdrawn);
        verify(rows,never()).alreadyRetried(any(),anyString());
        verify(work).finish(s,item,"ready",true);
        verify(authority).advance(eq(s),eq(run),any(),eq("READY"),eq("shots"));
        item.setStatus("ready").setMaxAttempts(3);
        when(rows.active(s)).thenReturn(List.of());
        var ready=pump.prepare(wake);
        assertFalse(ready.swap());assertEquals(List.of("shots"),ready.nodes());
        var target=frozen.target("story");
        when(authority.requireTarget(s,"plan",1,"shots","w-shots",target.executor(),true)).thenReturn(target);
        when(gateway.eligibility(current,"shots")).thenReturn(Eligibility.NOT_ELIGIBLE);
        assertEquals(TeamDispatchPump.ClaimResult.SKIPPED,pump.claim(wake,"shots"));
        pump.waiting(wake);
        verify(authority).advance(eq(s),eq(run),any(),eq("BLOCKED"),eq("NOT_ELIGIBLE"));
        verify(work,never()).claim(any(),anyString(),any(),anyLong());
        verify(gateway,never()).enqueue(any(),any());
    }
    @Test void doubleFailureCountsTheSharedSuccessorOnceBeforeOfferingRecovery() {
        setup("failed","failed","pending",497);
        assertTrue(pump.prepare(wake).swap());
        verify(authority).advance(eq(s),eq(run),argThat(next->"FAILED".equals(next.blockedReason())),eq("BLOCKED"),eq("FAILED"));
        root.setRewardStatus("blocked");
        assertTrue(dispatch.recoverable(current));
        dispatch.recover(current,List.of("shots","social"));
        verify(close).carry(current,2,List.of("merge","shots","social"));
        verify(work,times(3)).create(eq(s),eq(frozen),any(),anyMap());
    }
    @Test void doubleFailureOverCapacityNeverStartsReplacementOrTruncatesTheGraph() {
        for (int size:List.of(498,499,500)) {
            setup("failed","failed","pending",size);
            assertFalse(pump.prepare(wake).swap());
            root.setRewardStatus("blocked");
            assertFalse(dispatch.recoverable(current));
            assertEquals("TEAM_LIMIT",assertThrows(TeamFailure.class,()->dispatch.recover(current,List.of("shots","social"))).code());
            assertEquals(size,graph.size);
        }
        verify(authority,times(3)).advance(eq(s),eq(run),argThat(next->"TEAM_LIMIT".equals(next.blockedReason())),eq("BLOCKED"),eq("TEAM_LIMIT"));
        verify(work,never()).finish(any(),any(),anyString(),anyBoolean());
        verify(work,never()).create(any(),any(),any(),anyMap());
        verifyNoInteractions(close,gateway);
    }
    @Test void recoveryNeedsDrainedBranchesExactFailureSetAndCapacity() {
        root.setRewardStatus("blocked");
        setup("failed","ready","pending",3);
        assertFalse(dispatch.recoverable(current));
        setup("failed","failed","pending",3);
        assertThrows(TeamFailure.class,()->dispatch.recover(current,List.of("shots")));
        when(rows.active(s)).thenReturn(List.of(new Attempt("social","w-social",1,"e","r",1,"RECONCILING",2,0)));
        assertFalse(dispatch.recoverable(current));
        when(rows.active(s)).thenReturn(List.of());
        setup("failed","completed","pending",499);
        assertFalse(dispatch.recoverable(current));
        setup("failed","completed","pending",498);
        assertTrue(dispatch.recoverable(current));
        dispatch.recover(current,List.of("shots"));
        verify(store).ref(s,2,new NodeRef("social","w-social","v1",1));
        verify(work,times(2)).create(eq(s),eq(frozen),any(),anyMap());
        verify(close).carry(current,2,List.of("merge","shots"));
    }
    @Test void revisionKeepsUntargetedPortAndRejectsThirdRound() {
        root.setRewardStatus("reviewing");
        setup("completed","completed","submitted",3);
        var delivery=new TeamAccess.Delivery("d","1","a".repeat(64));
        when(authority.delivery(s,1)).thenReturn(Optional.of(delivery));
        var action=new TeamAccess.Revision("plan",1,2,delivery,List.of("shots"),"edit shots");
        when(rows.revisions(s)).thenReturn(2,1);
        assertThrows(TeamFailure.class,()->dispatch.revise(current,action));
        verifyNoInteractions(close);
        doAnswer(call->{graph.items.get("merge").setStatus("ready");return null;})
                .when(close).revise(current,action,2,List.of("shots"));
        dispatch.revise(current,action);
        verify(work).finish(s,graph.items.get("merge"),"cancelled",false);
        verify(store).ref(s,2,new NodeRef("social","w-social","v1",1));
    }
    @Test void recoveryCronDefaultsToTwoSecondsAndAcceptsOnlyShortContinuousCadences() {
        job.onApplicationEvent(null);
        verify(cron).register(new CronSchedule("client",job.getName(),"","0/2 * * * * *","UTC",CronSchedule.Misfire.COALESCE));
        for (String seconds:List.of("*","0/1","*/3","0/4","*/5")) {
            String expression=seconds+" * * * * *";
            env.setProperty("cyf.team.recovery-cron",expression);
            job.onApplicationEvent(null);
            verify(cron).register(new CronSchedule("client",job.getName(),"",expression,"UTC",CronSchedule.Misfire.COALESCE));
        }
    }
    @Test void unsafeRecoveryCronFailsStartupBeforeRegistrationEvenForRecoveryOnly() {
        for (String expression:List.of("0 * * * * *","0/6 * * * * *","*/30 * * * * *","0/2 0 * * * *",
                "*/2 * 9-17 * * *","@hourly","","0/0 * * * * *")) {
            env.setProperty("cyf.team.recovery-cron",expression);
            assertThrows(IllegalArgumentException.class,()->job.onApplicationEvent(null),expression);
        }
        env.setProperty("cyf.team.dispatch-enabled","false");
        env.setProperty("cyf.team.recovery-enabled","true");
        env.setProperty("cyf.team.recovery-cron","0 * * * * *");
        assertThrows(IllegalArgumentException.class,()->job.onApplicationEvent(null));
        assertFalse(job.registered(s));
        verifyNoInteractions(cron);
    }
    @Test void newOrdersRequireBothPartitionRegistrationAndExactlyOneLiveConsumer() {
        env.setActiveProfiles("grey");
        var swap=mock(Swap.class);
        when(policy.provider(Swap.class)).thenReturn(swap);
        assertFalse(dispatch.ready(s));
        job.onApplicationEvent(null);
        assertTrue(job.registered(s));
        assertFalse(dispatch.ready(s),"cron alone is not a consumer");
        var consumer=mock(SchedulingReadiness.class);
        beans.registerSingleton("consumer",consumer);
        assertFalse(dispatch.ready(s),"not started");
        when(consumer.ready("client","agent.team-dispatch")).thenReturn(true);
        assertTrue(dispatch.ready(s));
        assertFalse(dispatch.ready(new TeamScope("0","other","buyer","task")));
        assertFalse(dispatch.ready(new TeamScope("foreign","client","buyer","task")));
        when(consumer.ready("client","agent.team-dispatch")).thenReturn(false);
        assertFalse(dispatch.ready(s),"closed after registration");
        when(consumer.ready("client","agent.team-dispatch")).thenReturn(true);
        beans.registerSingleton("second",(SchedulingReadiness)(client,handler)->true);
        assertFalse(dispatch.ready(s),"ambiguous consumers");
    }
    @Test void coldPassLeavesRecruitDueAndStillRunsInitThenNextPassCanSign() {
        var consumer=mock(SchedulingReadiness.class);
        beans.registerSingleton("consumer",consumer);
        job.onApplicationEvent(null);
        var recruit=new TeamWakeups.Due(TeamWakeups.Kind.RECRUIT,s,"short-mandate",1,0);
        var init=new TeamWakeups.Due(TeamWakeups.Kind.INIT,s,"plan",1,0);
        when(hints.due("0","client",recruit.kind(),32)).thenReturn(List.of(recruit));
        when(hints.due("0","client",init.kind(),32)).thenReturn(List.of(init));
        job.executeScheduled(new ScheduledInvocation("0",new ScheduleKey("client",job.getName(),"cron:100",""),1));
        verify(hints,never()).due("0","client",recruit.kind(),32);
        verify(hints,never()).process(recruit);
        verify(hints).process(init);
        verify(consumer).ready("client","agent.team-dispatch");
        when(consumer.ready("client","agent.team-dispatch")).thenReturn(true);
        job.executeScheduled(new ScheduledInvocation("0",new ScheduleKey("client",job.getName(),"cron:200",""),1));
        verify(hints).process(recruit);
    }
    @Test void ownershipChangeRechecksReadinessUntilNewOwnerSettlesWithoutBlockingInit() {
        var consumer=mock(SchedulingReadiness.class);
        beans.registerSingleton("consumer",consumer);
        when(consumer.ready("client","agent.team-dispatch")).thenReturn(true,false,false,true);
        job.onApplicationEvent(null);
        var recruit=new TeamWakeups.Due(TeamWakeups.Kind.RECRUIT,s,"short-mandate",1,0);
        var init=new TeamWakeups.Due(TeamWakeups.Kind.INIT,s,"plan",1,0);
        when(hints.due("0","client",recruit.kind(),32)).thenReturn(List.of(recruit));
        when(hints.due("0","client",init.kind(),32)).thenReturn(List.of(init));
        for (int pass=1;pass<=4;pass++) {
            job.executeScheduled(new ScheduledInvocation("0",new ScheduleKey("client",job.getName(),"cron:"+pass,""),1));
            verify(hints,times(pass)).process(init);
            verify(hints,times(pass==4?2:1)).process(recruit);
        }
    }
    @Test void stoppingOrdersDoesNotStopSignedWorkButStoppingDispatchFencesEvenAnOldHint() {
        setup("ready","failed","pending",3);
        env.setProperty("cyf.team.enabled","false");
        assertEquals(List.of("shots"),pump.prepare(wake).nodes());
        env.setProperty("cyf.team.dispatch-enabled","false");
        assertTrue(pump.prepare(wake).nodes().isEmpty());
        assertEquals(TeamDispatchPump.ClaimResult.SKIPPED,pump.claim(wake,"shots"));
        verifyNoInteractions(gateway);
    }
    @Test void recoveryOnlyRestartConsumesSealsAndWithdrawsUnstartedWorkWithoutLaunching() {
        env.setProperty("cyf.team.enabled","false");
        env.setProperty("cyf.team.dispatch-enabled","false");
        env.setProperty("cyf.team.recovery-enabled","true");
        setup("running","claimed","pending",3);
        var staged=new Attempt("shots","w-shots",1,"e","r",1,"STAGED",2,0);
        var reserved=new Attempt("social","w-social",1,"other","r2",1,"RESERVED",3,Long.MAX_VALUE);
        when(rows.active(s)).thenReturn(List.of(staged,reserved));
        when(rows.attempts(eq("0"),eq("client"),eq("STAGED"),anyLong(),eq(32)))
                .thenReturn(List.of(new Due(s,"e",2,"STAGED",0)));
        when(rows.runs(eq("0"),eq("client"),anyLong(),eq(32))).thenReturn(List.of(wake));
        var target=frozen.target("story");
        when(authority.requireTarget(s,"plan",1,"shots","w-shots",target.executor(),false)).thenReturn(target);
        when(rows.outcome(s,staged)).thenReturn("ADOPTED");
        when(store.refs(s,1)).thenReturn(List.of(new NodeRef("shots","w-shots","v1",0)));
        var init=new TeamWakeups.Due(TeamWakeups.Kind.INIT,s,"plan",1,0);
        when(hints.due("0","client",init.kind(),32)).thenReturn(List.of(init));

        job.onApplicationEvent(null);
        assertTrue(job.registered(s));
        assertFalse(dispatch.ready(s));
        var definition=ArgumentCaptor.forClass(CronSchedule.class);
        verify(cron).register(definition.capture());
        job.executeScheduled(new ScheduledInvocation("0",definition.getValue().occurrence(100),1));
        verify(hints).process(init);
        verify(close).consume(current,"e");
        verify(rows,never()).defer(any(),anyLong());
        verify(gateway).reconcile(current,"other");
        verify(work,never()).claim(any(),anyString(),any(),anyLong());
        verify(gateway,never()).enqueue(any(),any());
    }
    @Test void registeredPartitionIgnoresForeignHintsAndOneFailureDoesNotLoseNext() {
        assertFalse(job.registered(s)); job.onApplicationEvent(null); assertTrue(job.registered(s));
        var definition=ArgumentCaptor.forClass(CronSchedule.class); verify(cron).register(definition.capture());
        var key=definition.getValue().occurrence(100);
        assertThrows(IllegalArgumentException.class,()->job.executeScheduled(new ScheduledInvocation("foreign",key,1)));
        var kind=TeamWakeups.Kind.INIT;
        var bad=new TeamWakeups.Due(kind,s,"bad",1,0);
        var foreign=new TeamWakeups.Due(kind,new TeamScope("0","other","buyer","task"),"x",1,0);
        var good=new TeamWakeups.Due(kind,s,"good",1,0);
        when(hints.due("0","client",kind,32)).thenReturn(List.of(bad,foreign,good));
        when(hints.process(bad)).thenThrow(TeamFailure.stale());
        job.executeScheduled(new ScheduledInvocation("0",key,1));
        verify(hints,never()).process(foreign); verify(hints).process(good);
    }
}
