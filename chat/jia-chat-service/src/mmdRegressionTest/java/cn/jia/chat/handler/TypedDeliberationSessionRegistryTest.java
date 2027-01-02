package cn.jia.chat.handler;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class TypedDeliberationSessionRegistryTest {
    private final TypedDeliberationSessionRegistry registry=new TypedDeliberationSessionRegistry();
    private final TypedDeliberationSessionRegistry.Scope scope=
            new TypedDeliberationSessionRegistry.Scope("0","owner","client");
    @Test void pageReadinessMatchesLiveAdmissionWithoutInspectingForeignBindings() {
        var requested = new java.util.HashSet<cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope>();
        var raw = TypedDeliberationDeclarationTest.declaration("READY");
        for (int i=0; i<129; i++) {
            String id="agent-"+i, owner="owner-"+(i%3);
            requested.add(new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("0","client",owner,id));
            registry.register("s"+i,"0",owner,"client",id,raw);
            registry.register("foreign"+i,"1",owner,"client",id,raw,()->{throw new AssertionError("foreign binding read");});
        }
        var live = new AtomicBoolean(true);
        registry.register("duplicate","0","owner-0","client","agent-0",TypedDeliberationDeclarationTest.declaration("UNAVAILABLE"),live::get);
        assertEquals(128,registry.readyScopes(requested).size());
        for (var target:requested) assertEquals(!target.agentId().equals("agent-0"),registry.ready(target));
        live.set(false);
        assertEquals(requested,registry.readyScopes(requested));
        registry.remove("s0");
        assertFalse(registry.readyScopes(requested).contains(new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("0","client","owner-0","agent-0")));
    }

    @Test void batchOnlyRequestsScopedRegistrationsAndDoesNotRetryMissingChannelById() {
        var auth=org.mockito.Mockito.mock(cn.jia.agent.service.TaskDeliberationRuntimeLookup.Channels.class);
        registry.setDiscussionChannels(auth);
        var raw=TypedDeliberationDeclarationTest.declaration("READY");
        var requested=new java.util.HashSet<cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope>();
        for(String id:java.util.List.of("a","b","outside")) {
            registry.registerObserved(id,"tenant","provider","client",id,raw,
                    ()->{throw new AssertionError("missing receipt must not use the direct check");},o->true,()->true);
            registry.registerObserved("other-"+id,"other","provider","client",id,raw,()->true,o->true,()->true);
            requested.add(new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope(
                    "tenant","client",id.equals("outside")?"other-owner":"provider",id));
        }
        assertTrue(registry.readyScopes(requested).isEmpty());
        var expected=java.util.Set.of(new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("tenant","client","provider","a"),
                new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("tenant","client","provider","b"));
        org.mockito.Mockito.verify(auth).observeDiscussionChannels(org.mockito.Mockito.eq(expected),org.mockito.Mockito.any());
        org.mockito.Mockito.verifyNoMoreInteractions(auth);
    }

    @Test void assignmentPinsOneLiveDeclarationWithoutRepeatingDurableReads() {
        var target=new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("0","client","owner","agent");
        var raw=TypedDeliberationDeclarationTest.declaration("READY");
        var reads=new java.util.concurrent.atomic.AtomicInteger();
        var connected=new AtomicBoolean(true);
        Runnable register=()->registry.registerObserved("s","0","owner","client","agent",raw,
                ()->reads.incrementAndGet()>0,o->true,connected::get);
        register.run();
        var original=registry.assignmentReadiness(target);
        assertTrue(original.getAsBoolean());
        assertTrue(original.getAsBoolean());
        assertEquals(1,reads.get());
        register.run();
        assertFalse(original.getAsBoolean());
        var next=registry.assignmentReadiness(target);
        assertTrue(next.getAsBoolean());
        registry.register("other","0","owner","client","agent",raw);
        assertFalse(next.getAsBoolean());
        registry.remove("other");
        connected.set(false);
        assertFalse(next.getAsBoolean());
        assertEquals(2,reads.get());
    }

    @Test void candidateAndAssignmentDoNotReuseAReplacedDeclaration() {
        var target = new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("tenant","client","owner","agent");
        var raw = TypedDeliberationDeclarationTest.declaration("READY");
        Runnable replaceDuringRead = () -> registry.register("s","tenant","owner","client","agent",raw,()->{
            registry.register("s","tenant","owner","client","agent",TypedDeliberationDeclarationTest.declaration("UNAVAILABLE"));
            return true;
        });
        replaceDuringRead.run();
        assertFalse(registry.ready(target));
        replaceDuringRead.run();
        assertTrue(registry.readyScopes(java.util.Set.of(target)).isEmpty());
        registry.register("s","tenant","owner","client","agent",raw);
        assertTrue(registry.ready(target));
        assertEquals(java.util.Set.of(target),registry.readyScopes(java.util.Set.of(target)));
    }

    @Test void pageDropsEarlierWithdrawalWhileCheckingAnotherCandidateWithoutSecondBindingRead() {
        var targets = new java.util.HashSet<cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope>();
        var reads = new java.util.ArrayList<String>();
        for (String id : java.util.List.of("a","b")) {
            targets.add(new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("tenant","client","owner",id));
            registry.register(id,"tenant","owner","client",id,TypedDeliberationDeclarationTest.declaration("READY"),()->{
                if (!reads.isEmpty()) registry.remove(reads.getFirst());
                reads.add(id);
                return true;
            });
        }
        var result = registry.readyScopes(targets);
        assertEquals(2,reads.size());
        assertEquals(java.util.Set.of(new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope(
                "tenant","client","owner",reads.getLast())),result);
    }

    @Test void recommendationRequiresExactRegistrationAndRejectsReplacementDuringObservation() {
        var target=new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("0","client","owner","agent");
        var other=new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("0","client","other","agent");
        var observation=new cn.jia.agent.service.RecommendationCatalogLookup.Observation() {};
        var raw=TypedDeliberationDeclarationTest.declaration("READY");
        registry.register("s","0","owner","client","agent",raw);
        assertFalse(registry.readyForRecommendation(target,"s",observation));
        registry.registerObserved("s","0","owner","client","agent",raw,()->{throw new AssertionError("second read");},o->o==observation,()->true);
        assertTrue(registry.readyForRecommendation(target,"s",observation));
        assertFalse(registry.readyForRecommendation(other,"s",observation));
        assertFalse(registry.readyForRecommendation(target,"other",observation));
        assertFalse(registry.readyForRecommendation(target,"s",new cn.jia.agent.service.RecommendationCatalogLookup.Observation() {}));
        registry.registerObserved("s","0","owner","client","agent",raw,()->true,o->{registry.remove("s");return true;},()->true);
        assertFalse(registry.readyForRecommendation(target,"s",observation));
        registry.registerObserved("s","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("UNAVAILABLE"),()->true,o->true,()->true);
        assertFalse(registry.readyForRecommendation(target,"s",observation));
    }

    @Test void assignmentReadinessRequiresDiscussionProtocolAndLiveBindingNotOutputFormats() {
        var executor = new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("0", "client", "owner", "agent");
        assertFalse(registry.ready(executor));
        for (Object raw : new Object[]{null, java.util.Map.of("schemaVersion", 1),
                TypedDeliberationDeclarationTest.declaration("UNAVAILABLE")}) {
            registry.register("s1", "0", "owner", "client", "agent", raw);
            assertFalse(registry.ready(executor));
        }
        var raw = TypedDeliberationDeclarationTest.declaration("READY");
        var live = new java.util.concurrent.atomic.AtomicBoolean(true);
        registry.register("s1", "0", "owner", "client", "agent", raw, live::get);
        assertTrue(registry.ready(executor));
        assertFalse(registry.ready(new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("0", "client", "task-owner", "agent")));
        live.set(false); assertFalse(registry.ready(executor)); live.set(true);
        registry.register("s2", "0", "owner", "client", "agent", raw);
        assertFalse(registry.ready(executor));
        registry.remove("s2"); assertTrue(registry.ready(executor));
        registry.remove("s1"); assertFalse(registry.ready(executor));
    }

    @Test void emptyFileOutputDeclarationDoesNotBlockAnAnswer() {
        var raw=TypedDeliberationDeclarationTest.declaration("READY");
        raw.put("nativeExecution",java.util.Map.of("schemaVersion",1,"executionProtocolVersion",6,
                "toolPolicyRef","NATIVE_LOCAL_FILES_V1","outputMimeTypes",java.util.List.of()));
        registry.register("s1","0","owner","client","agent",raw);
        assertTrue(registry.ready(new cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope("0","client","owner","agent")));
        assertFalse(registry.nativeScriptDeclared(scope,"agent","s1"));
    }

    @Test void exactOneCurrentReadySessionIsSelected() {
        registry.register("s1","0","owner","client","agent",
                TypedDeliberationDeclarationTest.declaration("READY"));
        var ready=registry.requireSingleReady(scope,"agent");
        assertEquals("s1",ready.sessionId());assertEquals("agent",ready.agentId());
    }
    @Test void duplicateReadySessionsAreAmbiguous() {
        registry.register("s1","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"));
        registry.register("s2","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"));
        assertThrows(IllegalStateException.class,()->registry.requireSingleReady(scope,"agent"));
    }
    @Test void revokedBindingAndUnavailableDeclarationAreRejected() {
        AtomicBoolean current=new AtomicBoolean(true);
        registry.register("s1","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"),current::get);
        current.set(false);assertThrows(IllegalStateException.class,()->registry.requireSingleReady(scope,"agent"));
        registry.remove("s1");registry.register("s2","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("UNAVAILABLE"));
        assertThrows(IllegalStateException.class,()->registry.requireSingleReady(scope,"agent"));
    }
    @Test void onlyAbsentOrExplicitlyUnavailableRuntimeIsAwaitable() {
        assertThrows(TypedDeliberationSessionRegistry.RuntimeNotReadyException.class,
                ()->registry.requireSingleReady(scope,"agent"));
        registry.register("s1","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("UNAVAILABLE"));
        assertThrows(TypedDeliberationSessionRegistry.RuntimeNotReadyException.class,
                ()->registry.requireSingleReady(scope,"agent"));
        registry.register("s1","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"));
        assertEquals("s1",registry.requireSingleReady(scope,"agent").sessionId());
    }
    @Test void undeclaredAndMalformedRuntimeArePermanentNotAwaitable() {
        for(Object declaration:new Object[]{null, java.util.Map.of("schemaVersion",1)}) {
            registry.register("s1","0","owner","client","agent",declaration);
            var failure=assertThrows(IllegalStateException.class,()->registry.requireSingleReady(scope,"agent"));
            assertFalse(failure instanceof TypedDeliberationSessionRegistry.RuntimeNotReadyException);
        }
    }
    @Test void ambiguityIsPermanentEvenWhenOneDeclarationIsUnavailable() {
        registry.register("s1","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("UNAVAILABLE"));
        registry.register("s2","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"));
        var failure=assertThrows(IllegalStateException.class,()->registry.requireSingleReady(scope,"agent"));
        assertFalse(failure instanceof TypedDeliberationSessionRegistry.RuntimeNotReadyException);
    }
    @Test void revokedSessionCannotWinButExactReconnectedSessionCanResume() {
        AtomicBoolean current=new AtomicBoolean(true);
        registry.register("old","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"),current::get);
        current.set(false);
        assertThrows(TypedDeliberationSessionRegistry.RuntimeNotReadyException.class,
                ()->registry.requireSingleReady(scope,"agent"));
        registry.register("foreign","0","other-owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"));
        assertThrows(TypedDeliberationSessionRegistry.RuntimeNotReadyException.class,
                ()->registry.requireSingleReady(scope,"agent"));
        registry.register("new","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"));
        assertEquals("new",registry.requireSingleReady(scope,"agent").sessionId());
        registry.remove("old");
        assertEquals("new",registry.requireSingleReady(scope,"agent").sessionId());
    }
    @Test void oneSocketMayHoldDistinctAgentDeclarationsWithoutOverwrite() {
        registry.register("s1","0","owner","client","agent-a",TypedDeliberationDeclarationTest.declaration("READY"));
        registry.register("s1","0","owner","client","agent-b",TypedDeliberationDeclarationTest.declaration("READY"));
        assertEquals("agent-a",registry.requireSingleReady(scope,"agent-a").agentId());
        assertEquals("agent-b",registry.requireSingleReady(scope,"agent-b").agentId());
        assertEquals(2,registry.size());
        registry.remove("s1");
        assertEquals(0,registry.size());
    }
    @Test void scopeAndAgentAreExactAndRemovalIsSessionLocal() {
        registry.register("s1","0","owner","client","agent",TypedDeliberationDeclarationTest.declaration("READY"));
        assertThrows(IllegalStateException.class,()->registry.requireSingleReady(new TypedDeliberationSessionRegistry.Scope("0","Owner","client"),"agent"));
        registry.remove("other");assertEquals(1,registry.size());registry.remove("s1");assertEquals(0,registry.size());
    }
    @Test void discussionReadinessDoesNotInventNativeExecutionPermission() {
        var declaration=TypedDeliberationDeclarationTest.declaration("READY");
        registry.register("s1","0","owner","client","agent",declaration);
        assertEquals("s1",registry.requireSingleReady(scope,"agent").sessionId());
        assertEquals("s1",registry.observeDiscussion(scope,"agent").sessionId());
        assertFalse(registry.nativeScriptDeclared(scope,"agent","s1"));
        declaration.put("nativeExecution",java.util.Map.of("schemaVersion",1,"executionProtocolVersion",6,
                "toolPolicyRef","NATIVE_LOCAL_FILES_V1","outputMimeTypes",java.util.List.of("text/plain"),
                "supportedToolPolicyRefs",java.util.List.of("NATIVE_SKILL_SCRIPT_V1")));
        registry.register("s1","0","owner","client","agent",declaration);
        assertEquals("s1",registry.requireSingleReady(scope,"agent").sessionId());
        assertTrue(registry.nativeScriptDeclared(scope,"agent","s1"));
        assertFalse(registry.nativeScriptDeclared(scope,"agent","old"));
        registry.remove("s1");
        assertFalse(registry.nativeScriptDeclared(scope,"agent","s1"));
    }
    @Test void observationNeverInvokesThePotentiallySqlBackedBindingValidator() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var declaration=TypedDeliberationDeclarationTest.declaration("READY");
        declaration.put("nativeExecution",java.util.Map.of("schemaVersion",1,"executionProtocolVersion",6,
                "toolPolicyRef","NATIVE_LOCAL_FILES_V1","outputMimeTypes",java.util.List.of("text/plain"),
                "supportedToolPolicyRefs",java.util.List.of("NATIVE_SKILL_SCRIPT_V1")));
        registry.register("s1","0","owner","client","agent",declaration,()->{calls.incrementAndGet();return false;});
        assertEquals("s1",registry.observeDiscussion(scope,"agent").sessionId());
        assertTrue(registry.nativeScriptDeclared(scope,"agent","s1"));
        assertEquals(0,calls.get());
        assertThrows(TypedDeliberationSessionRegistry.RuntimeNotReadyException.class,()->registry.requireSingleReady(scope,"agent"));
        assertEquals(1,calls.get());
    }

}
