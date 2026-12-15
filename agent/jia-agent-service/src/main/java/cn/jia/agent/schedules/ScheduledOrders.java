package cn.jia.agent.schedules;

import cn.jia.agent.api.PublishedToolOrders;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.mapper.ToolScheduleMapper.*;
import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.SkillCanonicalJson;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A scheduled tool grants no authority to choose another publication, pay, or accept another turn. */
@Component
@ConditionalOnProperty(name="cyf.task.scheduling.enabled",havingValue="true")
public class ScheduledOrders {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private final QuickToolMapper tools;
    private final PublishedToolOrders orders;
    private final boolean enabled;

    public ScheduledOrders(QuickToolMapper tools,PublishedToolOrders orders,
                       @Value("${jia.agent.quick-tools.task-orders-enabled:false}") boolean ordering,
                       @Value("${chat.delivery-review.enabled:false}") boolean review,
                       @Value("${chat.selected-output-finalization.enabled:false}") boolean submission) {
        this.tools=tools; this.orders=orders;
        enabled=ordering && review && submission;
    }

    public record Tool(String code,String publicationSha,String title,String inputLabel,String delivery,String resultSkill) {}

    private QuickToolMapper.Owner authorScope(OwnerScope s) {
        return new QuickToolMapper.Owner(s.tenantId(),s.clientId(),s.ownerJiacn());
    }

    List<Tool> catalog(OwnerScope owner,String persona) {
        if(!enabled) return List.of();
        return tools.scheduled(authorScope(owner),persona).stream().map(row -> published(row,persona))
                .filter(java.util.Objects::nonNull).toList();
    }

    private Tool published(QuickToolMapper.Scheduled row,String persona) {
        if(row==null) return null;
        var doc=JSON.readValue(row.document(),Map.class);
        if(persona.equals(doc.get("schedulePersona")) && "task".equals(doc.get("operation"))
                && doc.get("publication") instanceof Map<?,?> pub && "auto".equals(pub.get("acceptanceMode"))
                && "0".equals(String.valueOf(pub.get("priceWen"))) && textMime(pub.get("mime"))
                && pub.get("title") instanceof String title && pub.get("delivery") instanceof String delivery
                && doc.get("inputLabel") instanceof String label) {
            return new Tool(row.code(),hash(SkillCanonicalJson.write(pub)),title,label,delivery,(String)pub.get("resultSkill"));
        }
        return null;
    }

    Pin pin(OwnerScope owner,String payer,String persona,String code,String sha) {
        require(enabled,409,"TOOL_UNAVAILABLE");
        var tool=published(tools.scheduledByCode(authorScope(owner),code),persona);
        require(tool!=null && code.equals(tool.code()) && sha.equals(tool.publicationSha()),409,"TOOL_UNAVAILABLE");
        return new Pin(payer,code,sha,persona,tool.title(),tool.inputLabel(),tool.delivery(),tool.resultSkill());
    }

    static java.time.ZonedDateTime windowStart(Map<String,Object> rule,java.time.ZonedDateTime end,Long previous,long created) {
        if(previous!=null || "ONCE".equals(rule.get("mode")))
            return Instant.ofEpochMilli(previous==null?created:previous).atZone(end.getZone());
        var unit=java.time.temporal.ChronoUnit.valueOf((String)rule.get("unit"));
        try { return end.minus(((Number)rule.getOrDefault("every",1)).longValue(),unit); }
        catch(java.time.DateTimeException impossible) { return Instant.ofEpochMilli(created).atZone(end.getZone()); }
    }

    String place(OwnerScope owner,String id,Dispatch d) {
        String code=d.code(), sha=d.sha();
        pin(owner,d.payer(),d.persona(),code,sha);
        var actor=new Actor(d.payer(),owner.tenantId(),owner.clientId(),owner.ownerJiacn());
        var key=UUID.nameUUIDFromBytes((id+":"+d.nextAt()).getBytes(UTF_8)).toString();
        var data=ToolSchedules.decode(d.ruleJson());
        var schedule=ToolSchedules.compile(d.period(),d.endDate(),data);
        var end=Instant.ofEpochMilli(d.nextAt()).atZone(schedule.zone());
        var start=switch(d.period()) {
            case "RULE" -> windowStart(data,end,d.previousAt(),d.createdAt());
            case "DAILY" -> end.minusDays(1);
            case "WEEKLY" -> end.minusWeeks(1);
            case "MONTHLY" -> end.minusMonths(1);
            default -> throw new PositionSkillException(400,"INVALID_PERIOD");
        };
        // PublishedToolOrders supplies the tool's sealed delivery instructions. Only pass input data here.
        String request=SkillCanonicalJson.write(Map.of("input",d.input(),"period",data==null ? d.period() : data.getOrDefault("unit",data.get("mode")),
                "from",start.toOffsetDateTime().toString(),"until",end.toOffsetDateTime().toString()));
        // place locks and rechecks the publication hash, then creates, quotes and assigns in this transaction.
        var args=cn.jia.agent.service.ToolResultActions.decode(d.parametersJson());
        var action=args==null?null:new PublishedToolOrders.ActionInput(d.agent(),args,
                Math.min(schedule.calculator().endExclusive(),d.nextAt()+86400000L));
        var receipt=orders.place(actor,code,key,sha,request,false,List.of(),true,action);
        require(receipt.priceWen()==0 && "auto".equals(receipt.acceptanceMode()) && sha.equals(receipt.publicationSha())
                && code.equals(receipt.code()) && receipt.taskId()!=null,409,"TOOL_UNAVAILABLE");
        return receipt.taskId();
    }

    private static boolean textMime(Object mime) { return "text/plain".equals(mime) || "text/markdown".equals(mime); }

}
