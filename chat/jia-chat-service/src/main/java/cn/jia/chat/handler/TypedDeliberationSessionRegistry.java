package cn.jia.chat.handler;

import cn.jia.agent.service.TaskDeliberationRuntimeLookup;
import cn.jia.agent.service.RecommendationCatalogLookup.Observation;
import java.util.function.Predicate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/** Live authenticated-session index. Ambiguity is unavailable rather than an arbitrary winner. */
@Component
public final class TypedDeliberationSessionRegistry implements cn.jia.agent.service.TaskDeliberationRuntimeLookup {
    public record Scope(String tenantId, String ownerJiacn, String clientId) { }
    public record Session(String sessionId, Scope scope, String agentId,
            TypedDeliberationDeclaration declaration, long registeredAt,
            BooleanSupplier currentBinding, Predicate<Observation> observedBinding, BooleanSupplier liveBinding) { }
    public record Ready(String sessionId, String agentId, List<String> supportedOperations,
            Map<String, Object> frozenDeclaration) { }

    /** Only absence/reconnect or an explicit valid UNAVAILABLE declaration is awaitable.
     * Ambiguity and invalid/absent declarations retain the permanent fail-closed path. */
    public static final class RuntimeNotReadyException extends IllegalStateException {
        private RuntimeNotReadyException() {
            super("Typed deliberation runtime is unavailable");
        }
    }

    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private static final Predicate<Observation> DIRECT_ONLY = ignored -> false;
    private TaskDeliberationRuntimeLookup.Channels channels;

    @org.springframework.beans.factory.annotation.Autowired
    public void setDiscussionChannels(TaskDeliberationRuntimeLookup.Channels channels) {
        this.channels = Objects.requireNonNull(channels);
    }

    public void register(String sessionId, String tenantId, String ownerJiacn, String clientId,
            String agentId, Object rawDeclaration) {
        register(sessionId, tenantId, ownerJiacn, clientId, agentId, rawDeclaration, () -> true);
    }

    public void register(String sessionId, String tenantId, String ownerJiacn, String clientId,
            String agentId, Object rawDeclaration, BooleanSupplier currentBinding) {
        registerObserved(sessionId,tenantId,ownerJiacn,clientId,agentId,rawDeclaration,currentBinding,DIRECT_ONLY,currentBinding);
    }

    public void registerObserved(String sessionId, String tenantId, String ownerJiacn, String clientId,
            String agentId, Object rawDeclaration, BooleanSupplier currentBinding, Predicate<Observation> observedBinding, BooleanSupplier liveBinding) {
        Session value = new Session(exact(sessionId, 100),
                new Scope(exact(tenantId, 50), exact(ownerJiacn, 50), exact(clientId, 50)),
                exact(agentId, 100), TypedDeliberationDeclaration.parse(rawDeclaration),
                System.currentTimeMillis(), Objects.requireNonNull(currentBinding, "currentBinding"),
                Objects.requireNonNull(observedBinding, "observedBinding"), Objects.requireNonNull(liveBinding, "liveBinding"));
        sessions.put(key(value.sessionId(), value.agentId()), value);
    }

    public void remove(String sessionId) {
        if (sessionId != null) sessions.entrySet().removeIf(entry -> sessionId.equals(entry.getValue().sessionId()));
    }

    public Ready requireSingleReady(Scope scope, String agentId) {
        return selectReady(scope, agentId, true);
    }

    private Ready selectReady(Scope scope, String agentId, boolean validateBinding) {
        var selected = selectSession(scope, agentId, validateBinding);
        return new Ready(selected.sessionId(), selected.agentId(),
                selected.declaration().supportedOperations(), selected.declaration().frozenReceipt());
    }

    private Session selectSession(Scope scope, String agentId, boolean validateBinding) {
        Objects.requireNonNull(scope, "scope");
        String target = exact(agentId, 100);
        List<Session> matching = new ArrayList<>();
        for (Session session : sessions.values()) {
            if (scope.equals(session.scope()) && target.equals(session.agentId()) && (!validateBinding || current(session))) {
                matching.add(session);
            }
        }
        matching.sort(Comparator.comparing(Session::sessionId));
        if (matching.isEmpty()) throw new RuntimeNotReadyException();
        if (matching.size() != 1) {
            throw new IllegalStateException("Typed deliberation runtime is unavailable");
        }
        Session selected = matching.getFirst();
        if (!stillRegistered(selected) || selected.declaration().state() == TypedDeliberationDeclaration.State.UNAVAILABLE) {
            throw new RuntimeNotReadyException();
        }
        if (selected.declaration().state() != TypedDeliberationDeclaration.State.READY) {
            throw new IllegalStateException("Typed deliberation runtime is unavailable");
        }
        return selected;
    }

    @Override public BooleanSupplier assignmentReadiness(TaskDeliberationRuntimeLookup.Scope scope) {
        try {
            var selected = selectSession(new Scope(scope.tenantId(), scope.ownerJiacn(), scope.clientId()), scope.agentId(), true);
            return () -> stillSingleAndLive(selected);
        } catch (IllegalStateException unavailable) { return () -> false; }
    }

    // The durable check ran before the wallet lock. Do not repeat SQL under that lock.
    private boolean stillSingleAndLive(Session selected) {
        try {
            for (var other : sessions.values()) {
                if (other != selected && selected.scope().equals(other.scope()) && selected.agentId().equals(other.agentId())
                        && other.liveBinding().getAsBoolean()) return false;
            }
            return selected.liveBinding().getAsBoolean() && stillRegistered(selected);
        } catch (RuntimeException unavailable) { return false; }
    }

    /** Reuse the exact admission predicate; no independent readiness cache or presence inference. */
    @Override public boolean ready(cn.jia.agent.service.TaskDeliberationRuntimeLookup.Scope scope) {
        try {
            requireSingleReady(new Scope(scope.tenantId(), scope.ownerJiacn(), scope.clientId()), scope.agentId());
            return true;
        } catch (IllegalStateException unavailable) { return false; }
    }

    @Override public Set<TaskDeliberationRuntimeLookup.Scope> readyScopes(Set<TaskDeliberationRuntimeLookup.Scope> requested) {
        if (requested.isEmpty()) return Set.of();
        var targets = new HashSet<TaskDeliberationRuntimeLookup.Scope>();
        var pending = new HashMap<String,Session>();
        var ready = new HashMap<TaskDeliberationRuntimeLookup.Scope,Session>();
        for (var entry : sessions.entrySet()) {
            var session = entry.getValue();
            var scope = session.scope();
            var target = new TaskDeliberationRuntimeLookup.Scope(scope.tenantId(), scope.clientId(), scope.ownerJiacn(), session.agentId());
            if (!requested.contains(target)) continue;
            if (session.observedBinding() == DIRECT_ONLY) {
                if (current(session)) countCurrent(ready,target,session);
                continue;
            }
            // Pin the declaration before storage reads. A replacement must wait for the next observation.
            pending.put(entry.getKey(),session);
            targets.add(target);
        }
        if (channels != null && !targets.isEmpty()) channels.observeDiscussionChannels(targets,(target,sessionId,observation) -> {
            var session = pending.get(key(sessionId,target.agentId()));
            if (session == null || !session.scope().equals(new Scope(target.tenantId(),target.ownerJiacn(),target.clientId()))) return;
            // A missing or stale receipt is not permission to retry by session ID alone.
            if (session.observedBinding().test(observation)) countCurrent(ready,target,session);
        });
        ready.values().removeIf(session -> session == null || !stillRegistered(session));
        return Set.copyOf(ready.keySet());
    }

    private static void countCurrent(Map<TaskDeliberationRuntimeLookup.Scope,Session> ready,
                                     TaskDeliberationRuntimeLookup.Scope target, Session session) {
        // Count current sessions regardless of declaration: READY + UNAVAILABLE is ambiguous.
        boolean uniqueReady = !ready.containsKey(target) && session.declaration().state() == TypedDeliberationDeclaration.State.READY;
        ready.put(target, uniqueReady ? session : null);
    }

    /** Authentication has already excluded ambiguous channels. Still require this exact registration and live socket. */
    @Override public boolean readyForRecommendation(TaskDeliberationRuntimeLookup.Scope target,String sessionId,Observation observation) {
        if (sessionId==null || observation==null) return false;
        String key=key(sessionId,target.agentId());
        Session session=sessions.get(key);
        return session!=null && session.scope().equals(new Scope(target.tenantId(),target.ownerJiacn(),target.clientId()))
                && session.declaration().state()==TypedDeliberationDeclaration.State.READY
                && session.observedBinding().test(observation) && sessions.get(key)==session;
    }

    /** Observation only. Discussion readiness does not require file-generation
     * formats. Final admission still checks the authenticated current binding;
     * preparation hints must not invoke its potentially SQL-backed validator. */
    public Ready observeDiscussion(Scope scope, String agentId) {
        return selectReady(scope, agentId, false);
    }

    private Ready requireNativeDeclaration(Ready ready) {
        if (!(ready.frozenDeclaration().get("nativeExecution") instanceof Map<?,?> nativeExecution)
                || !(nativeExecution.get("outputMimeTypes") instanceof List<?> formats) || formats.isEmpty())
            throw new RuntimeNotReadyException();
        return ready;
    }

    /** Declaration on a socket already validated by the caller's live skill catalogue. */
    public boolean nativeScriptDeclared(Scope scope, String agentId, String sessionId) {
        return nativePolicyDeclared(scope,agentId,sessionId,"NATIVE_SKILL_SCRIPT_V1");
    }
    public boolean nativePolicyDeclared(Scope scope,String agentId,String sessionId,String policy) {
        try {
            Session session = sessions.get(key(sessionId, agentId));
            if (session == null || !scope.equals(session.scope())
                    || session.declaration().state() != TypedDeliberationDeclaration.State.READY) return false;
            Ready ready = requireNativeDeclaration(new Ready(session.sessionId(), session.agentId(),
                    session.declaration().supportedOperations(), session.declaration().frozenReceipt()));
            var nativeExecution = (Map<?,?>) ready.frozenDeclaration().get("nativeExecution");
            return Objects.equals(sessionId, ready.sessionId())
                    && nativeExecution.get("supportedToolPolicyRefs") instanceof List<?> refs && refs.contains(policy);
        } catch (IllegalStateException unavailable) { return false; }
    }

    public int size() { return sessions.size(); }

    private static String key(String sessionId, String agentId) {
        return sessionId + "\0" + agentId;
    }

    private boolean stillRegistered(Session session) {
        return sessions.get(key(session.sessionId(), session.agentId())) == session;
    }

    private static boolean current(Session session) {
        try { return session.currentBinding().getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private static String exact(String value, int max) {
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.codePointCount(0, value.length()) > max
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid typed deliberation session identity");
        }
        return value;
    }
}
