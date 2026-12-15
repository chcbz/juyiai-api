package cn.jia.agent.messaging;

import cn.jia.agent.mapper.MessageSendMapper;
import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import cn.jia.agent.security.AgentRuntimeAuthenticationService.Proof;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Shared message-send domain action. Only a fenced owner Runtime can take a message. No provider credentials here. */
@Service
public class MessageSendSkill {
    public static final String KEY="message-send";
    private final InstalledSkillDescriptorLookup installed;
    private final SkillManagementMapper managed;
    private final MessageSendMapper rows;
    private final boolean enabled;
    public MessageSendSkill(InstalledSkillDescriptorLookup installed,SkillManagementMapper managed,
            MessageSendMapper rows,@Value("${jia.agent.native-message.enabled:false}") boolean enabled) {
        this.installed=installed;this.managed=managed;this.rows=rows;this.enabled=enabled;
    }
    public record Message(String channel,String recipient,String title,String content) {
        @Override public String toString(){return "Message[redacted]";}
    }
    public record Selection(String installation,String host,String id,String sha) {}
    public record Result(String operation,String status) {}
    private static boolean text(String value,int limit) {
        return value!=null && !value.isBlank() && value.length()<=limit && value.chars().noneMatch(Character::isISOControl);
    }
    public static boolean valid(String channel,String account) {
        return text(account,254) && switch(channel) {
            case "EMAIL" -> account.matches("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+");
            case "WECHAT" -> account.matches("[A-Za-z0-9_-]{1,64}");
            default -> false;
        };
    }
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void requireRecipient(Scope s,String channel,String account) {
        var skill=current(s,null);
        require(enabled && "2.0.0".equals(skill.skillVersion()) && rows.grant(s,skill.installationId(),skill.packageSha256(),channel,account,true,System.currentTimeMillis())!=null,403,"RECIPIENT_REQUIRED");
    }
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public Result taskResult(Scope scope,String occurrence,Message message,long expires) {
        return claim(scope,occurrence,null,message,expires,false);
    }
    // Join the locked execution lease and snapshot. No I/O occurs under this lock.
    @Transactional(propagation=Propagation.MANDATORY)
    public Result execution(Scope scope,String execution,Selection selection,Message message,boolean receiptOnly) {
        require(selection!=null,403,"SKILL_REQUIRED");
        return claim(scope,execution,selection,message,Long.MAX_VALUE,receiptOnly);
    }
    private Result claim(Scope s,String key,Selection selection,Message m,long deadline,boolean receiptOnly) {
        boolean scheduled=selection==null;
        var skill=current(s,selection);
        String op=hash(SkillCanonicalJson.write(List.of(KEY,s.tenantId(),s.clientId(),s.ownerJiacn(),s.agentId(),scheduled,key)));
        var old=rows.receipt(op);
        require(m!=null && text(m.title(),120) && text(m.channel(),8) && text(m.recipient(),scheduled?254:64)
                && (scheduled || m.recipient().matches("[A-Za-z0-9_-]+")) && m.content()!=null && !m.content().isBlank()
                && m.content().getBytes(UTF_8).length<=65536,400,"INVALID_MESSAGE");
        String digest=hash(SkillCanonicalJson.write(List.of(m.channel(),m.recipient(),m.title(),m.content())));
        if(old!=null){require(digest.equals(old.requestSha()),409,"MESSAGE_CHANGED");return new Result(op,!enabled && ("QUEUED".equals(old.outcome()) || "SENDING".equals(old.outcome())) ? "UNCONFIGURED":old.outcome());}
        require(!receiptOnly,404,"DOMAIN_RECEIPT_NOT_FOUND");
        require("EMAIL".equals(m.channel()) || "WECHAT".equals(m.channel()),400,"INVALID_MESSAGE");
        long now=System.currentTimeMillis();
        if(deadline<=now)return new Result(op,"EXPIRED");
        if(!enabled || !"2.0.0".equals(skill.skillVersion()))return new Result(op,"UNCONFIGURED");
        var grant=rows.grant(s,skill.installationId(),skill.packageSha256(),m.channel(),m.recipient(),scheduled,now);
        require(grant!=null && valid(m.channel(),grant.account()) && (!scheduled || grant.account().equals(m.recipient())),403,"RECIPIENT_REQUIRED");
        require(rows.consume(grant.id(),System.currentTimeMillis())==1,409,"MESSAGE_LIMIT");
        long expires=Math.min(Math.min(grant.expiresAt(),deadline),now+(scheduled?180000L:60000L));
        String delivery=deliveryHash(s,skill.installationId(),skill.packageSha256(),op,m.channel(),grant.account(),m.title(),m.content());
        require(rows.begin(op,digest,grant.id(),now,scheduled,delivery,m.title(),m.content(),expires)==1,409,"MESSAGE_CONFLICT");
        return new Result(op,"QUEUED");
    }
    private InstalledSkillDescriptorLookup.Descriptor current(Scope s,Selection selection) {
        boolean scheduled=selection==null;
        // INSTRUCTION installations intentionally have admissionEnabled=false (legacy executables only).
        var state=managed.lockState(s.tenantId(),s.clientId(),s.agentId(),KEY);
        require(state!=null && Boolean.TRUE.equals(state.getDesiredEnabled())
                && state.getPendingChangeId()==null && state.getActiveInstallationId()!=null,403,"SKILL_REQUIRED");
        var matches=installed.readCurrent(s).skills().stream().filter(d->KEY.equals(d.skillKey()) && d.domainApi()
                && d.verifiedNative() && d.manifestSha256()==null && state.getActiveInstallationId().equals(d.installationId())
                && (scheduled || (d.isInstructionOn(selection.installation(),selection.host()) && d.installationId().equals(selection.id())
                && d.packageSha256().equals(selection.sha())))).toList();
        require(matches.size()==1,403,"SKILL_REQUIRED");
        return matches.getFirst();
    }
    private static String deliveryHash(Scope s,String id,String sha,String op,String channel,String account,String title,String content) {
        return hash(SkillCanonicalJson.write(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),s.agentId(),id,sha,op,channel,account,title,content)));
    }
    public record Delivery(String operation,String channel,String account,String title,String content,long expiresAt,String claim) {
        @Override public String toString(){return "Delivery[redacted]";}
    }
    private static String claimHash(Proof p,String op,String claim) {
        var s=p.scope();
        return hash(SkillCanonicalJson.write(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),s.agentId(),p.installationId(),
                p.hostId(),s.runtimeInstanceId(),p.sessionGeneration(),op,claim)));
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public List<Delivery> take(Proof p,String id,String sha,String operation) {
        require(enabled && (operation==null || operation.matches("[0-9a-f]{64}")),403,"MESSAGE_UNAVAILABLE");
        var a=p.scope();var s=new Scope(a.tenantId(),a.clientId(),a.ownerJiacn(),a.agentId());
        var skill=current(s,new Selection(p.installationId(),p.hostId(),id,sha));
        require("2.0.0".equals(skill.skillVersion()),403,"SKILL_REQUIRED");
        var row=rows.next(s,id,sha,operation,System.currentTimeMillis());
        if(row==null)return List.of();
        require(valid(row.channel(),row.account()) && row.deliverySha().equals(deliveryHash(s,id,sha,row.operation(),row.channel(),row.account(),row.title(),row.content())),409,"MESSAGE_CHANGED");
        String claim=UUID.randomUUID().toString();long now=System.currentTimeMillis();
        require(row.deadline()>now && rows.take(row.operation(),claimHash(p,row.operation(),claim),now)==1,409,"MESSAGE_CONFLICT");
        return List.of(new Delivery(row.operation(),row.channel(),row.account(),row.title(),row.content(),row.deadline(),claim));
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public Result finish(Proof p,String operation,String claim,String status) {
        require(enabled && operation!=null && operation.matches("[0-9a-f]{64}") && text(claim,36) && status!=null
                && List.of("ACCEPTED","REJECTED","UNKNOWN","UNCONFIGURED","EXPIRED").contains(status),400,"INVALID_MESSAGE_RESULT");
        require(rows.finish(operation,claimHash(p,operation,claim),status,System.currentTimeMillis())==1,409,"MESSAGE_CONFLICT");
        return new Result(operation,status);
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=30000)
    public void expire(){if(enabled)rows.expire(System.currentTimeMillis());}
}
