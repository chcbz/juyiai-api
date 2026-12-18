package cn.jia.agent.messaging;

import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.security.AgentRuntimeAuthenticationService.Proof;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import java.util.List;
import cn.jia.agent.security.AgentRuntimeAuthenticationService;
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
    private final AgentRuntimeAuthenticationService auth;
    public VideoResultSkill(InstalledSkillDescriptorLookup skills,SkillManagementMapper managed,
            AgentRuntimeAuthenticationService auth,@Value("${jia.agent.native-video.enabled:false}") boolean enabled) {
        this.skills=skills;this.managed=managed;this.enabled=enabled;this.auth=auth;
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
    // Operator configuration, not browser presence. Only a current registered session can bind it.
    public record Registration(Selection selection,long until) {}
    private record Account(Selection selection,String digest,String instance,long generation,long until,long observed) {
        boolean current(Proof proof) {
            return proof!=null && instance.equals(proof.scope().runtimeInstanceId()) && generation==proof.sessionGeneration();
        }
    }
    private final ConcurrentHashMap<Scope,Account> accounts=new ConcurrentHashMap<>();
    private static Scope scope(Proof proof) {
        var a=proof.scope();
        return new Scope(a.tenantId(),a.clientId(),a.ownerJiacn(),a.agentId());
    }
    private Proof registered(Scope s) {
        try {
            var p=auth.currentRegisteredProof(s.tenantId(),s.clientId(),s.agentId());
            return p!=null && scope(p).equals(s)?p:null;
        } catch(IllegalArgumentException stale){return null;}
    }
    public String boundMid(Scope scope,String publication) {
        require(enabled,409,"VIDEO_UNAVAILABLE");
        var account=accounts.get(scope);
        require(account!=null && account.until()>System.currentTimeMillis() && account.selection().publicationSha().equals(publication)
                && account.current(registered(scope)) && account.digest().equals(binding(scope,account.selection().mid(),publication,null,null)),
                409,"VIDEO_ACCOUNT_UNAVAILABLE");
        return account.selection().mid();
    }
    public boolean register(Proof proof,Registration request) {
        var s=scope(proof);
        require(request!=null && request.until()>System.currentTimeMillis() && proof.equals(registered(s)),403,"VIDEO_UNAVAILABLE");
        var account=new Account(request.selection(),binding(proof,request.selection()),proof.scope().runtimeInstanceId(),
                proof.sessionGeneration(),request.until(),System.nanoTime());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){
                accounts.merge(s,account,(old,next)->next.observed()-old.observed()>0?next:old);
            }
        });
        return true;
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
}
