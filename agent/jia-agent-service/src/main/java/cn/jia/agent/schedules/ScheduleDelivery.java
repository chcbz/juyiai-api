package cn.jia.agent.schedules;

import cn.jia.agent.mapper.ToolScheduleMapper.Pending;
import cn.jia.agent.messaging.MessageSendSkill;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.InstalledSkillDescriptorLookup;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Maps an accepted occurrence to the same domain action as the installed message-send skill. */
@Component
public class ScheduleDelivery {
    private final MessageSendSkill skill;
    private final String wechatContact;
    public ScheduleDelivery(MessageSendSkill skill,@Value("${jia.message.wechat.contact:}") String wechatContact) {
        this.skill=skill;this.wechatContact=wechatContact;
    }
    String wechatContact(){return wechatContact;}
    boolean configured(String channel){return skill.configured(channel);}
    String deliver(OwnerScope s,String id,Pending d,String content) {
        var scope=new Scope(s.tenantId(),s.clientId(),s.ownerJiacn(),d.agent());
        var message=new MessageSendSkill.Message(d.channel(),d.account(),d.title(),content);
        try {
            var claim=skill.scheduled(scope,id+":"+d.at(),message,Math.min(ToolSchedules.endExclusive(d.endDate()),d.at()+86400000L));
            return skill.dispatch(claim).status();
        } catch(PositionSkillException denied) {
            return switch(denied.getMessage()) {
                case "SKILL_REQUIRED" -> "SKILL_REQUIRED";
                case "RECIPIENT_REQUIRED" -> "NO_GRANT";
                case "MESSAGE_LIMIT" -> "RATE_LIMIT";
                default -> "REJECTED";
            };
        } catch(InstalledSkillDescriptorLookup.SourceUnavailable unavailable){return "UNCONFIGURED";}
        catch(RuntimeException uncertain){return "UNKNOWN";}
    }
}
