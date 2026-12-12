package cn.jia.agent.messaging;

import cn.jia.agent.mapper.MessageSendMapper;
import cn.jia.agent.mapper.skill.SkillManagementMapper;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import cn.jia.sms.service.MessageTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Shared message-send domain action. The runtime has neither recipient addresses nor provider secrets. */
@Service
public class MessageSendSkill {
    public static final String KEY="message-send";
    private final InstalledSkillDescriptorLookup installed;
    private final SkillManagementMapper managed;
    private final MessageSendMapper rows;
    private final ObjectProvider<MessageTransport> transports;
    public MessageSendSkill(InstalledSkillDescriptorLookup installed, SkillManagementMapper managed,
                            MessageSendMapper rows,ObjectProvider<MessageTransport> transports) {
        this.installed=installed;this.managed=managed;this.rows=rows;this.transports=transports;
    }
    public boolean configured(String channel) {
        var transport=transports.getIfAvailable();return transport!=null && transport.configured(channel);
    }
    public record Message(String channel,String recipient,String title,String content) {
        @Override public String toString(){return "Message[redacted]";}
    }
    public record Selection(String installation,String host,String id,String sha) {}
    public record Result(String operation,String status) {}
    public static final class Attempt {
        private final Result result;
        private final Message message;
        private final String account;
        private final long expires;
        private final AtomicBoolean used=new AtomicBoolean();
        private Attempt(Result result,Message message,String account,long expires){
            this.result=result;this.message=message;this.account=account;this.expires=expires;
        }
        private static Attempt prior(String op,String outcome){return new Attempt(new Result(op,outcome),null,null,0);}
    }
    private static boolean text(String value,int limit) {
        return value!=null && !value.isBlank() && value.length()<=limit && value.chars().noneMatch(Character::isISOControl);
    }
    static boolean valid(String channel,String account) {
        return text(account,254) && switch(channel) {
            case "EMAIL" -> account.matches("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+");
            case "SMS" -> account.matches("\\+?[1-9][0-9]{6,14}");
            case "WECHAT" -> account.matches("[A-Za-z0-9_-]{1,64}");
            default -> false;
        };
    }
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public Attempt scheduled(Scope scope,String occurrence,Message message,long expires) {
        return claim(scope,occurrence,null,message,expires,false);
    }
    // Join the locked execution lease and snapshot. Only the resulting private ticket can start I/O.
    @Transactional(propagation=Propagation.MANDATORY)
    public Attempt execution(Scope scope,String execution,Selection selection,Message message,boolean receiptOnly) {
        require(selection!=null,403,"SKILL_REQUIRED");
        return claim(scope,execution,selection,message,Long.MAX_VALUE,receiptOnly);
    }
    private Attempt claim(Scope s,String key,Selection selection,Message m,long deadline,boolean receiptOnly) {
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
        var skill=matches.getFirst();
        String op=hash(SkillCanonicalJson.write(List.of(KEY,s.tenantId(),s.clientId(),s.ownerJiacn(),s.agentId(),scheduled,key)));
        var old=rows.receipt(op);
        if(receiptOnly){require(old!=null,404,"DOMAIN_RECEIPT_NOT_FOUND");return Attempt.prior(op,old.outcome());}
        require(m!=null && text(m.title(),120) && text(m.channel(),8) && text(m.recipient(),scheduled?254:64)
                && (scheduled || m.recipient().matches("[A-Za-z0-9_-]+")) && m.content()!=null && !m.content().isBlank()
                && m.content().getBytes(UTF_8).length<=65536,400,"INVALID_MESSAGE");
        String digest=hash(SkillCanonicalJson.write(List.of(m.channel(),m.recipient(),m.title(),m.content())));
        if(old!=null){require(digest.equals(old.requestSha()),409,"MESSAGE_CHANGED");return Attempt.prior(op,old.outcome());}
        long now=System.currentTimeMillis();
        if(deadline<=now)return Attempt.prior(op,"EXPIRED");
        if(!configured(m.channel()))return Attempt.prior(op,"UNCONFIGURED");
        var grant=rows.grant(s,skill.installationId(),skill.packageSha256(),m.channel(),m.recipient(),scheduled,now);
        require(grant!=null && valid(m.channel(),grant.account()) && (!scheduled || grant.account().equals(m.recipient())),403,"RECIPIENT_REQUIRED");
        require(rows.consume(grant.id(),System.currentTimeMillis())==1,409,"MESSAGE_LIMIT");
        require(rows.begin(op,digest,grant.id(),now)==1,409,"MESSAGE_CONFLICT");
        return new Attempt(new Result(op,"SENDING"),m,grant.account(),Math.min(grant.expiresAt(),deadline));
    }
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public Result dispatch(Attempt ticket) {
        if(ticket.message==null || !ticket.used.compareAndSet(false,true))return ticket.result;
        String op=ticket.result.operation();var m=ticket.message;
        String result;
        try {
            result=transports.getObject().send(op,m.channel(),ticket.account,m.title(),m.content(),ticket.expires).name();
        } catch(RuntimeException uncertain){result="UNKNOWN";}
        return new Result(op,rows.finish(op,result,System.currentTimeMillis())==1?result:"UNKNOWN");
    }
}
