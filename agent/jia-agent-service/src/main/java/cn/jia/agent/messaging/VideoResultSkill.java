package cn.jia.agent.messaging;

import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.security.AgentRuntimeAuthenticationService.Proof;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;

/** One order, one submit authorization. Only read-only reconciliation after sealing. */
@Service
public class VideoResultSkill {
    public static final String KEY="bilibili-publish";
    private final JdbcTemplate db;
    private final InstalledSkillDescriptorLookup skills;
    private final SkillManagementMapper managed;
    private final boolean enabled;
    public VideoResultSkill(JdbcTemplate db,InstalledSkillDescriptorLookup skills,SkillManagementMapper managed,
            @Value("${jia.agent.native-video.enabled:false}") boolean enabled) {
        this.db=db;this.skills=skills;this.managed=managed;this.enabled=enabled;
    }
    public record Pin(String installationId,String packageSha256) {}
    public record Selection(String mid,String publicationSha,Pin creator,Pin publisher) {}
    public record Job(String operation,String phase,String sourceSha,String content,long deadline,String materialSha,String claim) {
        @Override public String toString(){return "Job[redacted]";}
    }
    public record Update(Selection selection,String operation,String claim,String materialSha,String bvid) {
        @Override public String toString(){return "Update[redacted]";}
    }
    public record Result(String phase,String link) {}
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
    // Runtime polls every 30s, including when there are no orders. Never infer an account from old orders.
    private record Account(String mid,String publication,String digest,long observedAt) {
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
    private String binding(Proof p,Selection selection){
        require(selection!=null,400,"VIDEO_SELECTION_REQUIRED");
        return binding(scope(p),selection.mid(),selection.publicationSha(),p,selection);
    }
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public Result progress(Scope s,String order,String mid,String content,long deadline) {
        require(enabled && sha(order),403,"VIDEO_UNAVAILABLE");
        String publication=db.queryForObject("SELECT publication_sha FROM agent_quick_tool_order WHERE operation_sha=? AND tenant_id=? AND client_id=? AND owner_jiacn=?",String.class,order,s.tenantId(),s.clientId(),s.ownerJiacn());
        String binding=binding(s,mid,publication,null,null), source=hash(content);
        long now=System.currentTimeMillis();
        if(deadline>now)db.update("""
                INSERT INTO agent_video_result(operation_sha,binding_sha,source_sha,source_text,deadline,phase,next_at)
                VALUES(?,?,?,?,?,'QUEUED',?) ON DUPLICATE KEY UPDATE operation_sha=operation_sha
                """,order,binding,source,content,deadline,now);
        var rows=db.query("SELECT phase,bvid FROM agent_video_result WHERE operation_sha=? AND binding_sha=? AND source_sha=? AND deadline=?",
                (r,i)->new Result(r.getString(1),"PUBLIC".equals(r.getString(1))?"https://www.bilibili.com/video/"+r.getString(2)+"/":null),order,binding,source,deadline);
        if(rows.size()!=1)return new Result("UNAVAILABLE",null);
        var result=rows.getFirst();
        return deadline<=now && result.link()==null?new Result("EXPIRED",null):result;
    }
    private String claim(Proof p,String op,String nonce){return digest(p.scope().runtimeInstanceId(),p.sessionGeneration(),op,nonce);}
    @Transactional(propagation=Propagation.MANDATORY)
    public List<Job> take(Proof p,Selection selection){
        String binding=binding(p,selection),nonce=UUID.randomUUID().toString();long now=System.currentTimeMillis();
        var jobs=db.query("""
                SELECT operation_sha,phase,source_sha,source_text,deadline,material_sha FROM agent_video_result
                WHERE binding_sha=? AND phase IN ('QUEUED','CHECK') AND next_at<=? AND deadline>?
                ORDER BY next_at,operation_sha LIMIT 1 FOR UPDATE SKIP LOCKED
                """,(r,i)->new Job(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getString(6),nonce),binding,now,now);
        rememberAfterCommit(scope(p),new Account(selection.mid(),selection.publicationSha(),binding,System.nanoTime()));
        if(jobs.isEmpty())return jobs;
        var j=jobs.getFirst();boolean first="QUEUED".equals(j.phase());
        require(!first || j.sourceSha().equals(hash(j.content())),409,"VIDEO_SOURCE_CHANGED");
        db.update("UPDATE agent_video_result SET phase=?,claim_sha=?,source_text=NULL,next_at=? WHERE operation_sha=?",
                first?"RENDER":"CHECK",claim(p,j.operation(),nonce),now+60000,j.operation());
        return jobs;
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public String update(Proof p,String verb,Update u){
        require(u!=null && sha(u.operation()) && u.claim()!=null && u.claim().length()==36,400,"INVALID_VIDEO_UPDATE");
        String binding=binding(p,u.selection());
        boolean seal="seal".equals(verb), publish="public".equals(verb), reject="reject".equals(verb);
        require((seal || publish || reject) && (reject || sha(u.materialSha())) && (publish ? u.bvid()!=null && u.bvid().matches("BV[0-9A-Za-z]{10}"):u.bvid()==null),400,"INVALID_VIDEO_RECEIPT");
        String target=seal?"CHECK":publish?"PUBLIC":"REJECTED";
        var now=System.currentTimeMillis();
        require(db.update("""
                UPDATE agent_video_result SET phase=?,material_sha=COALESCE(material_sha,?),bvid=?,claim_sha=NULL,next_at=?
                WHERE operation_sha=? AND binding_sha=? AND claim_sha=? AND deadline>?
                  AND phase=? AND material_sha <=> ?
                """,target,u.materialSha(),u.bvid(),now+30000,u.operation(),binding,claim(p,u.operation(),u.claim()),now,
                seal || u.materialSha()==null?"RENDER":"CHECK",seal?null:u.materialSha())==1,409,"VIDEO_CLAIM_CHANGED");
        return target;
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    public void expire(){
        long now=System.nanoTime();
        accounts.values().removeIf(account->account.expired(now));
        if(enabled)db.update("UPDATE agent_video_result SET phase='EXPIRED',source_text=NULL,claim_sha=NULL WHERE deadline<=? AND phase IN ('QUEUED','RENDER','CHECK')",System.currentTimeMillis());}
}
