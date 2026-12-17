package cn.jia.agent.messaging;

import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.security.AgentRuntimeAuthenticationService.Proof;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;

/** One order, one submit authorization. Only read-only reconciliation after sealing. */
@Service
public class VideoResultSkill {
    public static final String KEY="bilibili-publish";
    private final InstalledSkillDescriptorLookup skills;
    private final SkillManagementMapper managed;
    private final boolean enabled;
    public VideoResultSkill(InstalledSkillDescriptorLookup skills,SkillManagementMapper managed,
            @Value("${jia.agent.native-video.enabled:false}") boolean enabled) {
        this.skills=skills;this.managed=managed;this.enabled=enabled;
    }
    public record Pin(String installationId,String packageSha256) {}
    public record Selection(String mid,String publicationSha,Pin creator,Pin publisher) {}
    public record Job(String operation,String phase,String sourceSha,String content,long deadline,String materialSha,String claim) {
        @Override public String toString(){return "Job[redacted]";}
    }
    public record Update(Selection selection,String operation,String claim,String materialSha,String bvid) {
        @Override public String toString(){return "Update[redacted]";}
    }
    public static boolean mid(String value){return value!=null && value.matches("[1-9][0-9]{0,18}");}
    private static boolean sha(String value){return value!=null && value.matches("[0-9a-f]{64}");}
    private static String digest(Object... data){return hash(SkillCanonicalJson.write(List.of(data)));}
    private String binding(Scope s,String mid,String publication,Proof proof,Selection selection) {
        require(enabled && mid(mid) && sha(publication),403,"VIDEO_UNAVAILABLE");
        var current=skills.readCurrent(s).skills();
        var parts=new java.util.ArrayList<String>();
        for(String key:List.of(KEY,"video-create")) {
            var state=managed.lockState(s.tenantId(),s.clientId(),s.agentId(),key);
            require(state!=null && Boolean.TRUE.equals(state.getDesiredEnabled()) && state.getPendingChangeId()==null
                    && state.getActiveInstallationId()!=null,403,"VIDEO_SKILL_REQUIRED");
            var matches=current.stream().filter(d->key.equals(d.skillKey()) && d.verifiedNative() && d.domainApi()
                    && d.manifestSha256()==null && state.getActiveInstallationId().equals(d.installationId())).toList();
            require(matches.size()==1,403,"VIDEO_SKILL_REQUIRED");
            var d=matches.getFirst();
            if(proof!=null){
                var pin=KEY.equals(key)?selection.publisher():selection.creator();
                require(d.isInstructionOn(proof.installationId(),proof.hostId()) && new Pin(d.installationId(),d.packageSha256()).equals(pin),403,"VIDEO_PIN_CHANGED");
            }
            parts.addAll(List.of(key,d.installationId(),d.packageSha256(),d.runtimeInstallationId(),d.runtimeHostId()));
        }
        return digest(s.tenantId(),s.clientId(),s.ownerJiacn(),s.agentId(),mid,publication,parts);
    }
    // An authenticated take establishes the account. A heartbeat may only refresh the exact same binding.
    private record Presence(Selection selection,String installation,String host,String instance,long generation) {
        static Presence of(Proof proof,Selection selection) {
            return new Presence(selection,proof.installationId(),proof.hostId(),proof.scope().runtimeInstanceId(),proof.sessionGeneration());
        }
    }
    private record Account(Presence presence,String digest,long observedAt,Long emptyAt) {
        Account beat(long now){return new Account(presence,digest,now,emptyAt);}
        Account invalidate(){return new Account(presence,digest,observedAt,null);}
        String mid(){return presence.selection().mid();}
        String publication(){return presence.selection().publicationSha();}
        boolean expired(long now) { return now-observedAt>=90_000_000_000L; }
    }
    private final ConcurrentHashMap<Scope,Account> accounts=new ConcurrentHashMap<>();
    private static Scope scope(Proof proof) {
        var a=proof.scope();
        return new Scope(a.tenantId(),a.clientId(),a.ownerJiacn(),a.agentId());
    }
    public String boundMid(Scope scope,String publication) {
        require(enabled,409,"VIDEO_UNAVAILABLE");
        var account=accounts.get(scope);
        require(account!=null && account.publication().equals(publication) && !account.expired(System.nanoTime())
                && account.digest().equals(binding(scope,account.mid(),publication,null,null)),409,"VIDEO_ACCOUNT_UNAVAILABLE");
        return account.mid();
    }
    private void rememberAfterCommit(Scope scope,Account account) {
        if(!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                accounts.merge(scope,account,(old,next)->next.observedAt()-old.observedAt()>0?next:old);
            }
        });
    }
    public String binding(Proof p,Selection selection){
        require(selection!=null,400,"VIDEO_SELECTION_REQUIRED");
        return binding(scope(p),selection.mid(),selection.publicationSha(),p,selection);
    }
    public String resultBinding(Scope scope,String mid,String publication) {
        return binding(scope,mid,publication,null,null);
    }
    public void validateSelection(Selection selection) {
        require(selection!=null,400,"VIDEO_SELECTION_REQUIRED");
        require(enabled && mid(selection.mid()) && sha(selection.publicationSha()),403,"VIDEO_UNAVAILABLE");
    }
    // Snapshot before discovery: a concurrent commit must invalidate even a late empty probe.
    public Runnable idleObservation(Proof proof,Selection selection) {
        var scope=scope(proof);
        var previous=accounts.get(scope);
        long now=System.nanoTime();
        if(previous==null || previous.expired(now) || !previous.presence().equals(Presence.of(proof,selection)))
            return ()->observe(proof,selection); // first take establishes authority only
        return ()->{
            if(!TransactionSynchronizationManager.isSynchronizationActive())return;
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
                @Override public void afterCommit(){
                    accounts.computeIfPresent(scope,(key,current)->current==previous
                            ?new Account(current.presence(),current.digest(),now,now):current);
                }
            });
        };
    }
    public void invalidateIdle(Scope scope) {
        accounts.computeIfPresent(scope,(key,account)->account.invalidate());
    }
    public static String selectionDigest(Selection s) {
        return digest(s.mid(),s.publicationSha(),s.creator().installationId(),s.creator().packageSha256(),
                s.publisher().installationId(),s.publisher().packageSha256());
    }
    // No SQL, no grants and no renewal of an expired account. The empty timestamp never slides.
    public boolean renewIdle(Proof proof,String selectionSha) {
        if(!enabled || !sha(selectionSha) || !TransactionSynchronizationManager.isSynchronizationActive())return false;
        var scope=scope(proof);var account=accounts.get(scope);long now=System.nanoTime();
        if(account==null || account.expired(now) || account.emptyAt()==null || now-account.emptyAt()>=90_000_000_000L)return false;
        var selection=account.presence().selection();
        if(!account.presence().equals(Presence.of(proof,selection)) || !selectionDigest(selection).equals(selectionSha))return false;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){
                accounts.computeIfPresent(scope,(key,current)->current==account?account.beat(now):current);
            }
        });
        return true;
    }
    public String observe(Proof proof,Selection selection) {
        String digest=binding(proof,selection);
        rememberAfterCommit(scope(proof),new Account(Presence.of(proof,selection),digest,System.nanoTime(),null));
        return digest;
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    public void expire(){
        long now=System.nanoTime();
        accounts.values().removeIf(account->account.expired(now));
    }
}
