package cn.jia.agent.position;

import cn.jia.agent.service.AgentIdentityService;
import cn.jia.agent.service.PositionAuthority;
import cn.jia.agent.mapper.skill.SkillCatalogMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.*;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillState.*;

@Service
public class PositionSkillService implements PositionAuthority {
    public record View(String operationId, String resultId, long revision, PositionSkillState state) { }
    private final PositionSkillStore store;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    static Set<String> pendingChanges(PositionSkillState before, PositionSkillState next) {
        var agents=new HashSet<String>();
        next.installations().forEach((id,item)->{
            if ((item.state()==InstallState.INSTALL_PENDING || item.state()==InstallState.REMOVE_PENDING)
                    && !item.equals(before.installations().get(id))) agents.add(item.agentId());
        });
        return agents;
    }
    private void wake(Scope scope,PositionSkillState before,PositionSkillState next) {
        if(events==null)return;
        for(String agent:pendingChanges(before,next))
            events.publishEvent(new cn.jia.agent.entity.PositionWorkAvailable(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),agent));
    }
    private final AgentIdentityService identities;
    private final SkillCatalogMapper packages;
    private final TransactionTemplate tx;
    private final ObjectMapper codec = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    public PositionSkillService(PositionSkillStore store, AgentIdentityService identities,
            SkillCatalogMapper packages, PlatformTransactionManager manager) {
        this.store=store;this.identities=identities;this.packages=packages;this.tx=new TransactionTemplate(manager);
    }
    public View read(Scope scope) {
        scope(scope); var row=store.read(scope);
        return new View(null,null,row==null?0:row.revision(),row==null?PositionSkillState.empty():catalogState(scope,row.json()));
    }
    /** Current (locking) read for callers already holding the native/position transaction. */
    public PositionSkillState currentState(Scope scope) {
        return catalogState(scope,lockedRoot(scope).json());
    }
    /** Lock ownership/grant transitions without consulting an owner-local classification copy. */
    public void lockOwnerScope(Scope scope) { lockedRoot(scope); }
    private PositionSkillStore.Stored lockedRoot(Scope scope) {
        scope(scope);
        require(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive(),503,"POSITION_TRANSACTION_REQUIRED");
        return store.lock(scope,encode(PositionSkillState.empty()));
    }
    public View recovery(Scope scope, String key) {
        scope(scope); PositionSkillPolicy.key(key);
        return tx.execute(status->{
            var row=store.lock(scope,encode(PositionSkillState.empty()));
            var operation=store.operation(scope,key); require(operation!=null,404,"POSITION_OPERATION_NOT_FOUND");
            return new View(operation.id(),operation.resultId(),row.revision(),catalogState(scope,row.json()));
        });
    }
    public View defineSkill(Scope scope,String key,Skill skill) {
        return mutate(scope,key,"DEFINE_SKILL",skill,p->{
            require(skill!=null,400,"POSITION_SKILL_INVALID");
            var version=packages.selectApprovedProductVersion(scope.tenantId(),scope.clientId(),skill.productVersionId());
            require(version!=null && "APPROVED".equals(version.getReviewStatus())
                    && skill.key().equals(version.getSkillKey()),400,"POSITION_SKILL_NOT_APPROVED");
            // Validate the owner-local version binding before changing shared catalog facts.
            p.defineSkill(skill);
            var products=packages.selectSkillProductsForUpdate(scope.tenantId(),scope.clientId(),skill.key());
            var product=products.stream().filter(item->version.getProductId().equals(item.getProductId())).findFirst().orElse(null);
            require(product!=null,400,"POSITION_SKILL_NOT_APPROVED");
            if(skill.type()==SkillType.GENERAL) {
                require(products.stream().noneMatch(item->"POSITION".equals(item.getSkillType())),409,"POSITION_SKILL_IMMUTABLE");
            } else if(!"POSITION".equals(product.getSkillType())) {
                // Managing one's own appointments does not authorize changing a platform skill's type.
                authority(scope,PositionSkillPolicy.PLATFORM_SKILLS,true);
                require(packages.classifyPositionSkill(scope.tenantId(),scope.clientId(),product.getProductId(),
                        product.getVersion(),System.currentTimeMillis())==1,409,"POSITION_REVISION_CONFLICT");
            }
            return skill.key();
        });
    }
    public View upgrade(Scope scope,String requestId,String skill,String expected,String target) {
        PositionSkillPolicy.key(skill);PositionSkillPolicy.key(expected);PositionSkillPolicy.key(target);
        return mutate(scope,requestId,"UPGRADE_POSITION_SKILL",List.of(skill,expected,target),policy->{
            authority(scope,PositionSkillPolicy.PLATFORM_SKILLS,true);
            var old=packages.selectApprovedProductVersion(scope.tenantId(),scope.clientId(),expected);
            var next=packages.selectApprovedProductVersion(scope.tenantId(),scope.clientId(),target);
            require(old!=null && next!=null && skill.equals(old.getSkillKey()) && skill.equals(next.getSkillKey())
                    && old.getProductId().equals(next.getProductId()) && next.getVersionSequence()>old.getVersionSequence(),409,"POSITION_VERSION_CONFLICT");
            policy.upgrade(skill,expected,target);return skill;
        });
    }
    public View configure(Scope scope,String key,Position definition,long expectedRevision) {
        require(definition!=null,400,"POSITION_INVALID");
        return mutate(scope,key,"CONFIGURE_POSITION",List.of(definition,expectedRevision),p->{
            authority(scope,definition.resource(),definition.allowPublish());p.configure(definition,expectedRevision);return definition.id();
        });
    }
    public View appoint(Scope scope,String key,String positionId,String agentId) {
        scope(scope);PositionSkillPolicy.key(positionId);PositionSkillPolicy.key(agentId);
        // Match native lock order: binding/identity first, then the scope root. Never root -> identity.
        return tx.execute(status->{
            identities.lockActiveCanonicalAgentIdsInScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),List.of(agentId));
            return mutate(scope,key,"APPOINT",List.of(positionId,agentId),p->{
            var position=p.state().positions().get(positionId);require(position!=null,404,"POSITION_NOT_FOUND");
            authority(scope,position.resource(),position.allowPublish());
            var identity=identities.requireRegistrationIdentityInScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),agentId);
            require(agentId.equals(identity.getCanonicalAgentId()) && identity.getBindingId()!=null,403,"POSITION_AGENT_FORBIDDEN");
            return p.appoint(positionId,agentId,identity.getBindingId()).id();
            });
        });
    }
    public View resign(Scope scope,String key,String appointment) {
        return mutate(scope,key,"RESIGN",appointment,p->{p.resign(appointment);return appointment;});
    }
    public View uninstall(Scope scope,String key,String installation) {
        return mutate(scope,key,"UNINSTALL_GENERAL",installation,p->{p.uninstallGeneral(installation);return installation;});
    }
    public View retry(Scope scope,String key,String installation) {
        return mutate(scope,key,"RETRY_INSTALLATION",installation,p->{p.retry(installation);return installation;});
    }
    @Override public <T>T withAuthority(Scope scope,Grant grant,Supplier<T> commit) {
        scope(scope); require(grant!=null,403,"POSITION_AUTHORITY_REQUIRED");
        return tx.execute(status->{
            validateAuthority(scope,grant);
            return commit.get(); // The callback and revoke share the same REQUIRED DB transaction/root lock.
        });
    }
    @Override public <T>T withSkillManagementAuthority(Scope scope,Grant grant,Supplier<T> commit) {
        scope(scope);
        require(grant!=null && grant.workId()==null,403,"POSITION_AUTHORITY_REQUIRED");
        PositionSkillPolicy.key(grant.agentId());
        return tx.execute(status->{
            // Same order as appointment/native execution: binding/identity, then position root.
            identities.lockActiveCanonicalAgentIdsInScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),List.of(grant.agentId()));
            var identity=identities.requireRegistrationIdentityInScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),grant.agentId());
            require(grant.agentId().equals(identity.getCanonicalAgentId()) && Objects.equals(identity.getBindingId(),grant.bindingId()),
                    403,"POSITION_BINDING_CHANGED");
            var row=store.lock(scope,encode(PositionSkillState.empty()));
            new PositionSkillPolicy(catalogState(scope,row.json()),PositionSkillService::id).authorizeSkillManagement(
                    grant.appointmentId(),grant.appointmentRevision(),grant.positionRevision(),grant.agentId(),grant.bindingId(),grant.publish());
            authority(scope,PositionSkillPolicy.PLATFORM_SKILLS,grant.publish());
            return commit.get();
        });
    }
    /** Server-owned provider requirement; never deserialized from a tool request.
     * Error codes belong to the provider's existing public contract. */
    public Grant currentManagementGrant(Scope scope,String agent){
            var identity=identities.requireRegistrationIdentityInScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),agent);
            var state=currentState(scope);
            var appointment=state.appointments().values().stream()
                    .filter(value->value.active()&&agent.equals(value.agentId())
                            &&Objects.equals(identity.getBindingId(),value.bindingId()))
                    .filter(value->{var position=state.positions().get(value.positionId());
                        return position!=null&&position.allowPublish()&&PositionSkillPolicy.PLATFORM_SKILLS.equals(position.resource());})
                    .sorted(Comparator.comparing(cn.jia.agent.position.PositionSkillState.Appointment::id))
                    .findFirst().orElse(null);
            require(appointment!=null,403,"SKILL_PUBLICATION_FORBIDDEN");
            var position=state.positions().get(appointment.positionId());
            // This projection is not an authorization decision. The existing service validates
            // current appointment revisions and resource rights inside the mutation transaction.
            return new PositionAuthority.Grant(appointment.id(),appointment.revision(),position.revision(),
                    agent,appointment.bindingId(),null,true);
    }
    public record RequiredPositionSkill(String resource,String skillKey,String positionRequired,String skillRequired) {
        private boolean matches(Position p,boolean publish) {
            return p!=null && resource.equals(p.resource()) && (!publish || p.allowPublish()) && p.skillKeys().contains(skillKey);
        }
    }
    /** Unlocked catalog prefilter only. Never sufficient to admit a callback. */
    public boolean hasPositionSkill(Scope scope,String agentId,RequiredPositionSkill required) {
        scope(scope);
        var row=store.read(scope);
        if(row==null)return false;
        var state=decode(row.json());
        return state.appointments().values().stream().anyMatch(a->a.active() && agentId.equals(a.agentId())
                && required.matches(state.positions().get(a.positionId()),false));
    }
    /** Called inside the native identity/turn fence; this same root serializes resignation. */
    public Set<String> positionSkillInstallations(Scope scope, String agentId, long bindingId,
            String runtimeInstallationId, String runtimeHostId, RequiredPositionSkill required, boolean publish) {
        var state=currentState(scope);
        authority(scope,required.resource(),publish);
        boolean appointed=state.appointments().values().stream().anyMatch(a->a.active() && agentId.equals(a.agentId())
                && a.bindingId()==bindingId && required.matches(state.positions().get(a.positionId()),publish));
        require(appointed,403,required.positionRequired());
        var skill=state.skills().get(required.skillKey());
        require(skill!=null && skill.type()==SkillType.POSITION,403,required.skillRequired());
        var ids=new HashSet<String>();
        for(var i:state.installations().values())if(required.skillKey().equals(i.skillKey()) && agentId.equals(i.agentId())
                && bindingId==i.bindingId() && i.usable() && i.managedInstallationId()!=null
                && Objects.equals(runtimeInstallationId,i.runtimeInstallationId()) && Objects.equals(runtimeHostId,i.runtimeHostId())) {
            ids.add(i.managedInstallationId());
        }
        require(!ids.isEmpty(),403,required.skillRequired());
        return Set.copyOf(ids);
    }

    /** Read-only omission check inside the caller's transaction. A denied pending job must not mark
     * the native poll transaction rollback-only; callback mutations still use withAuthority. */
    public boolean authorityAvailable(Scope scope,Grant grant){
        require(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive(),503,"POSITION_TRANSACTION_REQUIRED");
        try{scope(scope);require(grant!=null,403,"POSITION_AUTHORITY_REQUIRED");validateAuthority(scope,grant);return true;}
        catch(PositionSkillException denied){if(denied.status()==403 || denied.status()==409)return false;throw denied;}
    }
    private void validateAuthority(Scope scope,Grant grant){
            var row=store.lock(scope,encode(PositionSkillState.empty()));
            var state=catalogState(scope,row.json());
            new PositionSkillPolicy(state,PositionSkillService::id).authorize(grant.appointmentId(),grant.appointmentRevision(),
                    grant.positionRevision(),grant.agentId(),grant.bindingId(),grant.workId(),grant.publish());
            var position=state.positions().get(state.appointments().get(grant.appointmentId()).positionId());
            authority(scope,position.resource(),grant.publish());
            var identity=identities.requireRegistrationIdentityInScope(scope.tenantId(),scope.clientId(),scope.ownerJiacn(),grant.agentId());
            require(grant.agentId().equals(identity.getCanonicalAgentId()) && Objects.equals(identity.getBindingId(),grant.bindingId()),
                    403,"POSITION_BINDING_CHANGED");
    }
    /** Called only inside an authenticated native fence; no user-provided scope or binding is accepted. */
    public <T>T runtimeState(Scope scope,String agentId,Function<PositionSkillPolicy,T> operation) {
        scope(scope);
        return tx.execute(status->{
            var row=store.lock(scope,encode(PositionSkillState.empty()));
            var before=catalogState(scope,row.json());
            var policy=new PositionSkillPolicy(before,PositionSkillService::id);
            var result=operation.apply(policy);
            String next=encode(policy.state());
            if(!next.equals(encode(before))){
                require(store.save(scope,row.revision(),next)==1,409,"POSITION_REVISION_CONFLICT");
                wake(scope,before,policy.state());
            }
            return result;
        });
    }
    private View mutate(Scope scope,String key,String action,Object request,Function<PositionSkillPolicy,String> mutation) {
        scope(scope);PositionSkillPolicy.key(key);String digest=hash(action+"\0"+encode(request));
        return tx.execute(status->{
            var row=store.lock(scope,encode(PositionSkillState.empty()));
            require(store.authorized(scope,"MANAGE_POSITIONS","positions"),403,"POSITION_MANAGEMENT_FORBIDDEN");
            var old=store.operation(scope,key);
            if(old!=null) {
                require(old.digest().equals(digest),409,"POSITION_IDEMPOTENCY_CONFLICT");
                return new View(old.id(),old.resultId(),row.revision(),catalogState(scope,row.json()));
            }
            var before=catalogState(scope,row.json());
            var policy=new PositionSkillPolicy(before,PositionSkillService::id);
            var result=mutation.apply(policy);
            require(store.save(scope,row.revision(),encode(policy.state()))==1,409,"POSITION_REVISION_CONFLICT");
            var operation=new PositionSkillStore.Operation(id(),digest,result);store.operation(scope,key,operation,action);
            wake(scope,before,policy.state());
            return new View(operation.id(),result,row.revision()+1,policy.state());
        });
    }
    private void authority(Scope scope,String resource,boolean publish) {
        if(PositionSkillPolicy.PLATFORM_SKILLS.equals(resource)) {
            require(store.authorized(scope,"SKILL_REVIEW",resource),403,"POSITION_RESOURCE_FORBIDDEN");
            if(publish)require(store.authorized(scope,"SKILL_PUBLISH",resource),403,"POSITION_PUBLISH_FORBIDDEN");
            return;
        }
        if(PositionSkillPolicy.PLATFORM_MODELS.equals(resource)) {
            require(store.authorized(scope,"MODEL_BIND",resource),403,"POSITION_RESOURCE_FORBIDDEN");
            if(publish)require(store.authorized(scope,"MODEL_PRICE",resource),403,"POSITION_PUBLISH_FORBIDDEN");
            return;
        }
        require(store.authorized(scope,"ARCHIVE_WRITE",resource),403,"POSITION_RESOURCE_FORBIDDEN");
        if(publish)require(store.authorized(scope,"ARCHIVE_PUBLISH",resource),403,"POSITION_PUBLISH_FORBIDDEN");
    }
    private static void scope(Scope scope) {
        require(scope!=null,403,"POSITION_SCOPE_REQUIRED");
        for(String v:Arrays.asList(scope.tenantId(),scope.clientId(),scope.ownerJiacn()))
            require(v!=null && !v.isBlank() && v.equals(v.strip()) && v.length()<=50,403,"POSITION_SCOPE_INVALID");
        require(!"0".equals(scope.ownerJiacn()),403,"POSITION_SCOPE_INVALID");
    }
    private String encode(Object value) {
        try{return codec.writeValueAsString(value);}catch(Exception failure){throw new PositionSkillException(503,"POSITION_STATE_UNAVAILABLE");}
    }
    /** Legacy JSON type fields remain readable, but are not an independent classification authority.
     * Reads do not rewrite stored JSON; normal lifecycle mutations persist their resulting state. */
    private PositionSkillState catalogState(Scope scope,String json) {
        var state=decode(json);
        if(state.skills().isEmpty())return state;
        var positionKeys=new HashSet<>(packages.selectPositionSkillKeys(scope.tenantId(),scope.clientId()));
        var bindings=new TreeMap<String,Skill>();
        state.skills().forEach((key,skill)->bindings.put(key,new Skill(skill.key(),
                positionKeys.contains(key)?SkillType.POSITION:SkillType.GENERAL,skill.productVersionId())));
        return new PositionSkillState(state.schemaVersion(),bindings,state.positions(),state.appointments(),state.installations());
    }
    private PositionSkillState decode(String json) {
        try{return codec.readValue(json,PositionSkillState.class);}catch(Exception failure){throw new PositionSkillException(503,"POSITION_STATE_UNAVAILABLE");}
    }
    public static String hash(String value) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static String id(){return "ps_"+UUID.randomUUID().toString().replace("-","");}
}
