package cn.jia.agent.security;

import cn.jia.agent.config.AgentTaskEventsGate;
import cn.jia.agent.dao.AgentIdentityRegistryDao;
import cn.jia.agent.dao.AgentRuntimeDao;
import cn.jia.agent.dao.AgentRuntimeV1InstallationDao;
import cn.jia.agent.entity.AgentRuntimeEntity;
import cn.jia.agent.entity.AgentRuntimeV1InstallationEntity;
import cn.jia.agent.entity.AgentRuntimeV1SessionRequest;
import cn.jia.agent.entity.AgentRuntimeV1SessionResponse;
import cn.jia.agent.service.AgentIdentityService;
import cn.jia.agent.service.TaskDeliberationRuntimeLookup;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.user.security.AccountSecurityService;
import cn.jia.user.security.AccountSecuritySnapshot;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Installation-derived credentials. Persistent subject/host/generation/digest are the fence.
 * Local bindings prove channel liveness only, never ownership. No API-key execution fallback.
 */
@Service
public class AgentRuntimeAuthenticationService implements cn.jia.agent.service.AuthenticatedRuntimeOperation,
        TaskDeliberationRuntimeLookup.Channels {
    private static final Pattern AGENT_REFERENCE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AgentRuntimeDao runtimes;
    private final AgentRuntimeV1InstallationDao installations;
    private final AgentIdentityRegistryDao registry;
    private final AgentIdentityService identities;
    private final AccountSecurityService accounts;
    private final AgentTaskEventsGate gate;
    private final FixedTenantAdmissionPolicy tenantAdmission;
    private final Map<AgentRuntimeAuthentication.Scope, Binding> bindings = new ConcurrentHashMap<>();

    public AgentRuntimeAuthenticationService(AgentRuntimeDao runtimes, AgentRuntimeV1InstallationDao installations,
            AgentIdentityRegistryDao registry, AgentIdentityService identities,
            AccountSecurityService accounts, AgentTaskEventsGate gate, FixedTenantAdmissionPolicy tenantAdmission) {
        this.runtimes = runtimes; this.installations = installations; this.registry = registry;
        this.identities = identities; this.accounts = accounts; this.gate = gate;
        this.tenantAdmission = Objects.requireNonNull(tenantAdmission);
    }

    /** Caller holds the ACTIVE installation lock after verifying its Bearer. */
    public AgentRuntimeV1SessionResponse issue(AgentRuntimeV1InstallationEntity installation,
            AgentRuntimeV1SessionRequest request, long now) {
        if (installation == null || request == null || !"ACTIVE".equals(installation.getStatus())
                || !exact(installation.getTenantId(), 50) || !exact(installation.getClientId(), 50)
                || !exact(request.hostId(), 100) || !exact(request.runtimeInstanceId(), 100)
                || request.runtimeInstanceId().equals(installation.getCanonicalAgentId())) throw denied();
        requireAdmitted(installation.getTenantId(), installation.getClientId());
        requireAdmitted(request.tenantId(), request.clientId());
        if (!installation.getTenantId().equals(request.tenantId())
                || !installation.getClientId().equals(request.clientId())
                || !installation.getCanonicalAgentId().equals(request.canonicalAgentId())
                || !installation.getInstallationId().equals(request.installationId())) throw denied();
        // Resolve the current relationship; suspended history remains readable but cannot issue sessions.
        // The installation binds the full subject, not an owner supplied by the caller.
        var candidates = registry.selectByMap(Map.of("tenant_id", installation.getTenantId(),
                "client_id", installation.getClientId(), "live_agent_id", installation.getCanonicalAgentId()));
        if (candidates == null || candidates.size() != 1) throw denied();
        var candidate = candidates.getFirst();
        if (!Objects.equals(installation.getTenantId(), candidate.getTenantId())
                || !Objects.equals(installation.getClientId(), candidate.getClientId())
                || !Objects.equals(installation.getCanonicalAgentId(), candidate.getCanonicalAgentId())) throw denied();
        var identity = identities.requireRegistrationIdentityInScope(installation.getTenantId(),
                installation.getClientId(), candidate.getOwnerJiacn(), installation.getCanonicalAgentId());
        var binding = identities.requireActiveBinding(identity, null);
        if (identity == null || binding == null || binding.getId() == null
                || !installation.getCanonicalAgentId().equals(identity.getCanonicalAgentId())) throw denied();
        var account = account(candidate.getOwnerJiacn());
        // Preserve binding/identity-before-runtime locking used by first registration.
        var row = runtimes.lockInScope(installation.getTenantId(), installation.getClientId(), installation.getCanonicalAgentId());
        if (row == null) {
            // The global legacy unique-agent key must not be used to steal another scope's row.
            if (runtimes.findByAgentId(installation.getCanonicalAgentId()) != null) throw denied();
            row = new AgentRuntimeEntity().setAgentId(installation.getCanonicalAgentId())
                    .setName(installation.getCanonicalAgentId()).setOwnerJiacn(candidate.getOwnerJiacn())
                    .setBindingId(binding.getId()).setStatus("offline");
            row.setTenantId(installation.getTenantId()); row.setClientId(installation.getClientId());
        } else if (!candidate.getOwnerJiacn().equals(row.getOwnerJiacn())
                || !Objects.equals(binding.getId(), row.getBindingId())) throw denied();
        if (row.getRuntimeInstallationId() != null || row.getRuntimeHostId() != null
                || row.getRuntimeInstanceId() != null || row.getRuntimeSessionGeneration() != null) {
            if (!installation.getInstallationId().equals(row.getRuntimeInstallationId())
                    || !request.hostId().equals(row.getRuntimeHostId()) || row.getRuntimeSessionGeneration() == null
                    || row.getRuntimeSessionGeneration() <= 0 || row.getRuntimeInstanceId() == null) throw denied();
        }
        long generation;
        try { generation = Math.addExact(row.getRuntimeSessionGeneration() == null ? 0 : row.getRuntimeSessionGeneration(), 1); }
        catch (ArithmeticException exhausted) { throw denied(); }
        byte[] bytes = new byte[32]; RANDOM.nextBytes(bytes);
        String token = "rts1_" + HexFormat.of().formatHex(bytes);
        // Fits existing token_hash VARCHAR(200); epoch survives API restart without extra schema.
        String verifier = "urs1:" + digestHex(token) + ":" + account.userId() + ":" + account.authEpoch();
        row.setRuntimeInstallationId(installation.getInstallationId()).setRuntimeHostId(request.hostId())
                .setRuntimeInstanceId(request.runtimeInstanceId()).setRuntimeSessionGeneration(generation)
                .setTokenHash(verifier).setStatus("offline").setLastSeenAt(now);
        int changed = row.getId() == null ? runtimes.insert(row) : runtimes.updateById(row);
        if (changed != 1) throw denied();
        return new AgentRuntimeV1SessionResponse(installation.getInstallationId(), installation.getTenantId(),
                installation.getClientId(), installation.getCanonicalAgentId(), request.hostId(),
                request.runtimeInstanceId(), generation, "AgentRuntime", token, "/ws/agent/channel", "CHANNEL_PENDING");
    }

    /** Native proof validated without depending on a live channel: WS handshake and terminal ACK recovery. */
    @Transactional(rollbackFor = Exception.class)
    public Proof verify(AgentRuntimeAuthenticationFilter.SessionHeaders headers) {
        return verify(headers, false);
    }

    private Proof verify(AgentRuntimeAuthenticationFilter.SessionHeaders headers, boolean requireChannel) {
        if (headers == null || !validToken(headers.token()) || !validAgentReference(headers.agentId())
                || headers.installationId() == null || !headers.installationId().matches("rti_[0-9a-f]{32}")
                || !exact(headers.hostId(), 100) || !exact(headers.runtimeInstanceId(), 100)
                || headers.runtimeInstanceId().equals(headers.agentId()) || headers.sessionGeneration() <= 0) throw denied();
        var installation = installations.lock(headers.installationId());
        if (installation == null || !"ACTIVE".equals(installation.getStatus())
                || !headers.installationId().equals(installation.getInstallationId())
                || !headers.agentId().equals(installation.getCanonicalAgentId())) throw denied();
        requireAdmitted(installation.getTenantId(), installation.getClientId());
        var row = runtimes.findInScope(installation.getTenantId(), installation.getClientId(), headers.agentId());
        if (row == null || row.getTokenHash() == null) throw denied();
        String[] verifier = row.getTokenHash().split(":", -1);
        if (verifier.length != 4 || !"urs1".equals(verifier[0])
                || !MessageDigest.isEqual(verifier[1].getBytes(StandardCharsets.US_ASCII),
                        digestHex(headers.token()).getBytes(StandardCharsets.US_ASCII))) throw denied();
        long userId, epoch;
        try { userId = Long.parseLong(verifier[2]); epoch = Long.parseLong(verifier[3]); }
        catch (NumberFormatException invalid) { throw denied(); }
        var proof = new Proof(new AgentRuntimeAuthentication.Scope(installation.getTenantId(), installation.getClientId(),
                row.getOwnerJiacn(), headers.agentId(), headers.runtimeInstanceId()), installation.getInstallationId(),
                headers.hostId(), headers.sessionGeneration(), verifier[1], userId, epoch);
        validateRow(proof, installation, row, false);
        if (requireChannel) {
            // This request still holds the installation lock. Reuse only its own rows,
            // retaining the registered identity, account, status and live socket checks.
            var binding = bindings.get(proof.scope());
            if (binding == null || !binding.proof().equals(proof) || !binding.connected().getAsBoolean()) throw denied();
            validateRow(proof, installation, row, true);
            if (!binding.connected().getAsBoolean() || bindings.get(proof.scope()) != binding) throw denied();
        }
        return proof;
    }

    // Filter entry point must own the transaction: its call to verify() is a self-invocation.
    @Transactional(rollbackFor = Exception.class)
    public AgentRuntimeAuthentication authenticate(AgentRuntimeAuthenticationFilter.SessionHeaders headers, boolean requireChannel) {
        Proof proof = verify(headers, requireChannel);
        var authentication = new AgentRuntimeAuthentication(proof.scope());
        authentication.setDetails(proof);
        return authentication;
    }

    /** Authenticated HTTP proof must be the filter's own full-scope details, not body fields. */
    public static Proof requireProof(org.springframework.security.core.Authentication authentication) {
        if (!(authentication instanceof AgentRuntimeAuthentication runtime) || !runtime.isAuthenticated()
                || !(runtime.getDetails() instanceof Proof proof)
                || !runtime.getPrincipal().equals(proof.scope())) throw denied();
        return proof;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public <T> T withAuthenticatedRuntime(java.security.Principal principal,
            java.util.function.Function<cn.jia.agent.service.AuthenticatedRuntimeOperation.Scope, T> operation) {
        return withAuthenticatedDevice(principal, device -> operation.apply(device.subject()));
    }

    @Override @Transactional(rollbackFor = Exception.class)
    public <T> T withAuthenticatedDevice(java.security.Principal principal,
            java.util.function.Function<cn.jia.agent.service.AuthenticatedRuntimeOperation.Device,T> operation) {
        if (!(principal instanceof org.springframework.security.core.Authentication authentication)) throw denied();
        var proof=requireProof(authentication);var scope=proof.scope();
        return withFence(proof,false,()->operation.apply(new cn.jia.agent.service.AuthenticatedRuntimeOperation.Device(
                new cn.jia.agent.service.AuthenticatedRuntimeOperation.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),scope.agentId()),
                new cn.jia.agent.service.AgentManagedSessionLookup.SessionFence(proof.installationId(),proof.hostId(),scope.runtimeInstanceId(),proof.sessionGeneration()))));
    }

    /** Native business commit boundary. This entry point owns a proxy transaction;
     * the internal call to withFence() must never rely on self-invocation advice. */
    @Transactional(rollbackFor = Exception.class)
    public <T> T withNativeFence(org.springframework.security.core.Authentication authentication, Supplier<T> operation) {
        return withFence(requireProof(authentication), false, operation);
    }

    /** Money admission may consult live evidence; it grants no authority to an arbitrary caller. */
    public Proof currentRegisteredProof(String tenantId, String clientId, String agentId) {
        requireAdmitted(tenantId, clientId);
        Proof result = null;
        for (var binding : bindings.values()) {
            var candidate = binding.proof();
            var scope = candidate.scope();
            if (!tenantId.equals(scope.tenantId()) || !clientId.equals(scope.clientId())
                    || !agentId.equals(scope.agentId())) continue;
            try {
                if (!current(binding)) continue;
            } catch (IllegalArgumentException stale) {
                // Older boot entries are liveness hints, not authority. A valid current boot
                // must not be starved by the previous one still awaiting socket close.
                continue;
            }
            if (result != null) throw denied();
            result = candidate;
        }
        if (result == null) throw denied();
        return result;
    }

    /** Read-only observation for multiple discovered candidates. Persistent rows and account snapshots
     * are shared only within this call. New work and money admission still use their original fences. */
    public Map<String,Proof> currentRegisteredProofs(String tenant,String client,Set<String> requested) {
        var result = new java.util.HashMap<String,Proof>();
        observeRecommendationChannels(tenant, client, requested, (proof, channel) -> result.put(proof.scope().agentId(), proof));
        return Map.copyOf(result);
    }

    /** Synchronous evidence for a read-only channel check. It is neither a grant
     * nor a proof that a durable write may proceed. Never carries across observations or threads. */
    public final class RecommendationChannel implements cn.jia.agent.service.RecommendationCatalogLookup.Observation {
        private final Thread reader = Thread.currentThread();
        private Binding observed;
        private RecommendationChannel(Binding observed) { this.observed = observed; }

        public String sessionId() {
            return Thread.currentThread()==reader && observed!=null ? observed.sessionId() : null;
        }

        // Object identity, never the equal public wire fields. A new bind after disconnect mints new receipts.
        public boolean issued(Receipt receipt) {
            if(Thread.currentThread()!=reader || observed==null || receipt==null)return false;
            return receipt==observed.enabledReceipt() || receipt==observed.disabledReceipt();
        }

        public boolean matches(String sessionId, String tenant, String client, String owner, String agent, String instance) {
            if (Thread.currentThread() != reader) return false;
            var b = observed;
            if (b == null || !b.sessionId().equals(sessionId)) return false;
            var scope = b.proof().scope();
            return scope.tenantId().equals(tenant) && scope.clientId().equals(client) && scope.ownerJiacn().equals(owner)
                    && scope.agentId().equals(agent) && scope.runtimeInstanceId().equals(instance)
                    && b.connected().getAsBoolean() && bindings.get(scope) == b;
        }
    }

    /** Live evidence only, after the caller's persistent validation. Both observations must
     * belong to this registration, including when a reconnect reused the same session ID. */
    public boolean matchesCurrentChannel(Proof proof, java.util.function.Predicate<RecommendationChannel> matches) {
        var binding=bindings.get(proof.scope());
        return binding!=null && binding.proof().equals(proof) && matchesChannel(binding,matches);
    }

    /** Recheck an observation in this request without retaining a Proof or a channel reader. */
    public boolean matchesObservedChannel(AgentRuntimeAuthentication.Scope scope,Object identity,
                                          java.util.function.Predicate<RecommendationChannel> matches) {
        var binding=bindings.get(scope);
        return binding!=null && binding.channelIdentity()==identity && matchesChannel(binding,matches);
    }

    private boolean matchesChannel(Binding binding,java.util.function.Predicate<RecommendationChannel> matches) {
        if (!binding.connected().getAsBoolean()) return false;
        var channel=new RecommendationChannel(binding);
        try {
            return matches.test(channel) && binding.connected().getAsBoolean() && bindings.get(binding.proof().scope())==binding;
        } finally { channel.observed=null; }
    }

    @Override public void observeDiscussionChannels(Set<TaskDeliberationRuntimeLookup.Scope> requested,
                                                    TaskDeliberationRuntimeLookup.ChannelReader reader) {
        record Partition(String tenant, String client) {}
        var batches = new java.util.HashMap<Partition,Set<String>>();
        for (var executor : requested) {
            var partition = new Partition(executor.tenantId(),executor.clientId());
            batches.computeIfAbsent(partition,k -> new java.util.HashSet<>()).add(executor.agentId());
        }
        batches.forEach((partition,ids) -> observeRecommendationChannels(partition.tenant(),partition.client(),ids,(proof,channel) -> {
            var scope = proof.scope();
            var executor = new TaskDeliberationRuntimeLookup.Scope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),scope.agentId());
            if (requested.contains(executor)) reader.accept(executor,channel.sessionId(),channel);
        }));
    }

    public void observeRecommendationChannels(String tenant, String client, Set<String> requested,
            java.util.function.BiConsumer<Proof,RecommendationChannel> read) {
        observeRecommendationChannels(tenant,client,requested,null,read);
    }

    /** Preview only. A current session for a newer binding cannot stand in for the observed offer. */
    public void observeBoundChannels(String tenant,String client,Map<String,Long> bindingsByAgent,
            java.util.function.BiConsumer<Proof,RecommendationChannel> read) {
        observeRecommendationChannels(tenant,client,bindingsByAgent.keySet(),bindingsByAgent,read);
    }

    private void observeRecommendationChannels(String tenant,String client,Set<String> requested,
            Map<String,Long> expectedBindings,java.util.function.BiConsumer<Proof,RecommendationChannel> read) {
        requireAdmitted(tenant,client);
        var live=new java.util.ArrayList<Binding>();
        for(var entry:bindings.values()){
            var scope=entry.proof().scope();
            if(tenant.equals(scope.tenantId())&&client.equals(scope.clientId())&&requested.contains(scope.agentId())
                    &&entry.connected().getAsBoolean())live.add(entry);
        }
        var accepted=new java.util.HashMap<String,Binding>();var ambiguous=new java.util.HashSet<String>();
        for(int from=0;from<live.size();from+=128){
            var batch=live.subList(from,Math.min(from+128,live.size()));
            var agents=new java.util.HashSet<String>();var installs=new java.util.HashSet<String>();
            for(var b:batch){agents.add(b.proof().scope().agentId());installs.add(b.proof().installationId());}
            var installRows=installations.registeredProofRows(tenant,client,installs).stream().collect(java.util.stream.Collectors.toMap(AgentRuntimeV1InstallationEntity::getInstallationId,x->x));
            var runtimeRows=runtimes.registeredProofRows(tenant,client,agents).stream().collect(java.util.stream.Collectors.toMap(AgentRuntimeEntity::getAgentId,x->x));
            var owners=new java.util.HashMap<String,java.util.Map<String,Long>>();var eligible=new java.util.ArrayList<Binding>();
            var accountsHere=new java.util.HashMap<String,AccountSecuritySnapshot>();
            for(var b:batch){var p=b.proof();var scope=p.scope();var row=runtimeRows.get(scope.agentId());
                try{validateSubject(p,installRows.get(p.installationId()),row,true,()->accountsHere.computeIfAbsent(scope.ownerJiacn(),this::account));}
                catch(IllegalArgumentException stale){continue;}
                if(expectedBindings!=null && !Objects.equals(expectedBindings.get(scope.agentId()),row.getBindingId()))continue;
                owners.computeIfAbsent(scope.ownerJiacn(),k->new java.util.HashMap<>()).put(scope.agentId(),row.getBindingId());eligible.add(b);
            }
            owners.replaceAll((owner,expected)->identities.observedActiveBindings(tenant,client,owner,expected));
            for(var b:eligible){var p=b.proof();var scope=p.scope();var id=scope.agentId();
                if(!Objects.equals(runtimeRows.get(id).getBindingId(),owners.get(scope.ownerJiacn()).get(id))
                        || !b.connected().getAsBoolean() || bindings.get(scope)!=b)continue;
                if(accepted.putIfAbsent(id,b)!=null)ambiguous.add(id);
            }
        }
        accepted.forEach((id,b) -> {
            if (ambiguous.contains(id) || !b.connected().getAsBoolean() || bindings.get(b.proof().scope()) != b) return;
            var channel = new RecommendationChannel(b);
            try { read.accept(b.proof(), channel); }
            finally { channel.observed = null; }
        });
    }

    /** No secret is retained in WS attributes or the registry. */
    public Receipt bind(String sessionId, Proof proof, BooleanSupplier connected) {
        if (!exact(sessionId, 128) || proof == null || connected == null || !connected.getAsBoolean()) throw denied();
        requireAdmitted(proof.scope().tenantId(), proof.scope().clientId());
        validateCurrent(proof, true);
        // Repeated declarations on one authenticated socket retain their channel
        // identity. A new socket/proof still replaces and fences the previous one.
        var binding=bindings.compute(proof.scope(), (scope, previous) -> previous != null
                && previous.sessionId().equals(sessionId) && previous.proof().equals(proof)
                ? previous : new Binding(sessionId, proof, connected));
        var scope = proof.scope();
        return gate.allows(scope.tenantId(),scope.clientId()) ? binding.enabledReceipt() : binding.disabledReceipt();
    }

    public void disconnect(String sessionId) {
        bindings.entrySet().removeIf(entry -> entry.getValue().sessionId().equals(sessionId));
    }

    /** Local liveness hint for an already authenticated proof. Identity only, never a credential or a fence. */
    public Object currentChannelIdentity(Proof proof) {
        if (proof == null) return null;
        var binding = bindings.get(proof.scope());
        return binding != null && binding.proof().equals(proof) && binding.connected().getAsBoolean()
                && bindings.get(proof.scope()) == binding ? binding.channelIdentity() : null;
    }

    public boolean isCurrentBinding(String sessionId, String tenantId, String clientId,
            String ownerJiacn, String agentId, String runtimeInstanceId) {
        var scope = new AgentRuntimeAuthentication.Scope(tenantId, clientId, ownerJiacn, agentId, runtimeInstanceId);
        Binding binding = bindings.get(scope);
        return binding != null && binding.sessionId().equals(sessionId) && current(binding);
    }

    /** Validate this exact registry entry, not a fresh entry found by session ID. No proof cache:
     * each observation checks persistence, then confirms the same channel survived the read. */
    private boolean current(Binding binding) {
        var scope = binding.proof().scope();
        if (bindings.get(scope) != binding || !binding.connected().getAsBoolean()) return false;
        validateCurrent(binding.proof(), true);
        return binding.connected().getAsBoolean() && bindings.get(scope) == binding;
    }

    public void validateCurrent(Proof proof, boolean registered) {
        var installation = installations.findInScope(proof.scope().tenantId(), proof.scope().clientId(), proof.installationId());
        var row = runtimes.findInScope(proof.scope().tenantId(), proof.scope().clientId(), proof.scope().agentId());
        validateRow(proof, installation, row, registered);
    }

    /** Full-scope fences remain held through the callback's joined business/D06 transaction. */
    @Transactional(rollbackFor = Exception.class)
    public <T> T withFence(Proof proof, boolean registration, Supplier<T> operation) {
        return fenced(proof, registration, null, operation);
    }

    /** Registered traffic must retain the exact socket across lock acquisition and validation. */
    @Transactional(rollbackFor = Exception.class)
    public <T> T withRegisteredFence(Proof proof, String sessionId, Supplier<T> operation) {
        if (proof == null) throw denied();
        var binding = bindings.get(proof.scope());
        if (binding == null || !binding.sessionId().equals(sessionId) || !binding.proof().equals(proof)
                || !binding.connected().getAsBoolean()) throw denied();
        return fenced(proof, false, binding, operation);
    }

    private <T> T fenced(Proof proof, boolean registration, Binding binding, Supplier<T> operation) {
        if (proof == null) throw denied();
        var scope = proof.scope();
        var installation = installations.lock(proof.installationId());
        // Joined callbacks may lock binding/identity again. Acquire them before runtime,
        // matching the status monitor; runtime -> binding otherwise deadlocks with it.
        try {
            var identity = identities.lockRegistrationIdentityInScope(
                    scope.tenantId(), scope.clientId(), scope.ownerJiacn(), scope.agentId());
            if (registration) identities.activateForFirstRegistration(identity);
        } catch (DataAccessException unavailable) { throw unavailable; }
        catch (RuntimeException invalidIdentity) { throw denied(); }
        var row = runtimes.lockInScope(scope.tenantId(), scope.clientId(), scope.agentId());
        // Registration identity was checked while locking. Registered sockets additionally
        // require active identity and online/busy status, using the same locked rows.
        validateRow(proof, installation, row, binding != null);
        if (binding != null && (!binding.connected().getAsBoolean() || bindings.get(scope) != binding)) throw denied();
        return operation.get();
    }

    private void validateRow(Proof proof, AgentRuntimeV1InstallationEntity installation, AgentRuntimeEntity row, boolean registered) {
        var scope=proof.scope();validateSubject(proof,installation,row,registered,()->account(scope.ownerJiacn()));
        try {
            var identity = registered ? identities.requireActiveIdentityForBinding(scope.tenantId(), scope.clientId(),
                    scope.ownerJiacn(), row.getBindingId(), scope.agentId())
                    : identities.requireRegistrationIdentityInScope(scope.tenantId(), scope.clientId(), scope.ownerJiacn(), scope.agentId());
            if (identity == null || !scope.agentId().equals(identity.getCanonicalAgentId())
                    || !Objects.equals(identity.getBindingId(), row.getBindingId())
                    || identities.requireActiveBinding(identity, null) == null) throw denied();
        } catch (DataAccessException unavailable) { throw unavailable; }
        catch (RuntimeException invalidIdentity) { throw denied(); }
    }

    private void validateSubject(Proof proof,AgentRuntimeV1InstallationEntity installation,AgentRuntimeEntity row,boolean registered,Supplier<AccountSecuritySnapshot> account) {
        var scope = proof.scope();
        requireAdmitted(scope.tenantId(), scope.clientId());
        String verifier = "urs1:" + proof.tokenDigest() + ":" + proof.userId() + ":" + proof.authEpoch();
        if (installation == null || row == null || !"ACTIVE".equals(installation.getStatus())
                || !exact(scope.tenantId(), 50) || !scope.tenantId().equals(installation.getTenantId())
                || !scope.clientId().equals(installation.getClientId()) || !scope.agentId().equals(installation.getCanonicalAgentId())
                || !proof.installationId().equals(installation.getInstallationId())
                || !scope.agentId().equals(row.getAgentId()) || !scope.tenantId().equals(row.getTenantId())
                || !scope.clientId().equals(row.getClientId()) || !Objects.equals(scope.ownerJiacn(), row.getOwnerJiacn())
                || !proof.installationId().equals(row.getRuntimeInstallationId()) || !proof.hostId().equals(row.getRuntimeHostId())
                || !scope.runtimeInstanceId().equals(row.getRuntimeInstanceId())
                || !Objects.equals(proof.sessionGeneration(), row.getRuntimeSessionGeneration())
                || row.getBindingId() == null || !verifier.equals(row.getTokenHash())
                || (registered && !Set.of("online", "busy").contains(row.getStatus()))
                || !account.get().matches(proof.userId(), scope.ownerJiacn(), proof.authEpoch())) throw denied();
    }

    private void requireAdmitted(String tenantId, String clientId) {
        try { tenantAdmission.requireAdmitted(tenantId, clientId); }
        catch (IllegalArgumentException denied) { throw denied(); }
    }

    private AccountSecuritySnapshot account(String ownerJiacn) {
        var account = accounts.findUniqueByExactJiacn(ownerJiacn).orElseThrow(AgentRuntimeAuthenticationService::denied);
        if (!Objects.equals(ownerJiacn, account.jiacn()) || !account.isAuthenticatable()) throw denied();
        return account;
    }
    static String digestHex(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
    static boolean exact(String value, int max) {
        return value != null && !value.isBlank() && value.equals(value.strip()) && value.length() <= max
                && value.chars().noneMatch(c -> Character.isISOControl(c) || Character.isSurrogate((char) c));
    }
    static boolean validAgentReference(String agent) { return agent != null && AGENT_REFERENCE.matcher(agent).matches(); }
    static boolean validToken(String token) { return token != null && token.matches("rts1_[0-9a-f]{64}"); }
    static IllegalArgumentException denied() { return new IllegalArgumentException("AGENT_RUNTIME_UNAUTHENTICATED"); }
    private record Binding(String sessionId, Proof proof, BooleanSupplier connected, Receipt enabledReceipt, Receipt disabledReceipt,
                           Object channelIdentity) {
        Binding(String sessionId,Proof proof,BooleanSupplier connected) {
            this(sessionId,proof,connected,receipt(proof,true),receipt(proof,false),new Object());
        }
        private static Receipt receipt(Proof proof,boolean enabled) {
            var scope=proof.scope();
            return new Receipt("native-runtime-v1",scope.tenantId(),scope.clientId(),scope.ownerJiacn(),scope.agentId(),
                    scope.runtimeInstanceId(),proof.installationId(),proof.hostId(),proof.sessionGeneration(),enabled);
        }
    }
    public record Proof(AgentRuntimeAuthentication.Scope scope, String installationId, String hostId,
                        long sessionGeneration, String tokenDigest, long userId, long authEpoch) {
        @Override public String toString() { return "AgentRuntimeProof[sessionGeneration=" + sessionGeneration + ", verifier=REDACTED]"; }
    }
    public record Receipt(String scheme, String tenantId, String clientId, String ownerJiacn, String agentId,
                          String runtimeInstanceId, String installationId, String hostId, long sessionGeneration,
                          boolean contextPackEnabled) { }
}
