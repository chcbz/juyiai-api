package cn.jia.agent.schedules;

import cn.jia.agent.api.PublishedToolOrders;
import cn.jia.agent.config.ScheduledToolProperties;
import cn.jia.agent.config.ScheduledToolProperties.Binding;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.mapper.ToolScheduleMapper.*;
import cn.jia.agent.mapper.QuickToolMapper;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.PersonalWorkspaceExecutionService;
import cn.jia.agent.service.SkillCanonicalJson;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A scheduled tool grants no authority to choose another publication, pay, or accept another turn. */
@Component
@EnableConfigurationProperties(ScheduledToolProperties.class)
@ConditionalOnProperty(name="cyf.task.scheduling.enabled",havingValue="true")
public class ScheduledOrders {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final int MAX_BYTES=65536;
    private final QuickToolMapper tools;
    private final PublishedToolOrders orders;
    private final PersonalWorkspaceExecutionService executions;
    private final ScheduledToolProperties config;
    private final boolean enabled;

    public ScheduledOrders(QuickToolMapper tools,PublishedToolOrders orders,PersonalWorkspaceExecutionService executions,
                       ScheduledToolProperties config,
                       @Value("${jia.agent.quick-tools.task-orders-enabled:false}") boolean ordering,
                       @Value("${chat.delivery-review.enabled:false}") boolean review,
                       @Value("${chat.selected-output-finalization.enabled:false}") boolean submission) {
        this.tools=tools; this.orders=orders; this.executions=executions; this.config=config;
        enabled=ordering && review && submission;
    }

    public record Tool(String code,String publicationSha,String title,String inputLabel,String delivery) {}

    List<Tool> catalog(OwnerScope owner,String persona) {
        if(!enabled) return List.of();
        return config.bindings().stream().filter(b -> persona.equals(b.persona())).distinct()
                .map(b -> published(owner,b)).filter(java.util.Objects::nonNull).toList();
    }

    private Tool published(OwnerScope owner,Binding binding) {
        String code=binding.code(), sha=binding.publicationSha();
        if(code==null || !code.matches("t_[A-Za-z0-9_-]{22}") || sha==null || !sha.matches("[0-9a-f]{64}")) return null;
        String document=tools.publishedInScope(owner.tenantId(),owner.clientId(),code);
        if(document==null) return null;
        var doc=JSON.readValue(document,Map.class);
        if("task".equals(doc.get("operation")) && doc.get("publication") instanceof Map<?,?> pub
                && sha.equals(hash(SkillCanonicalJson.write(pub))) && "auto".equals(pub.get("acceptanceMode"))
                && "0".equals(String.valueOf(pub.get("priceWen"))) && textMime(pub.get("mime"))
                && pub.get("title") instanceof String title && pub.get("delivery") instanceof String delivery
                && doc.get("inputLabel") instanceof String label) {
            return new Tool(code,sha,title,label,delivery);
        }
        return null;
    }

    Pin pin(OwnerScope owner,String payer,String persona,String code,String sha) {
        var binding=new Binding(persona,code,sha);
        require(enabled && config.bindings().contains(binding),409,"TOOL_UNAVAILABLE");
        var tool=published(owner,binding);
        require(tool!=null,409,"TOOL_UNAVAILABLE");
        return new Pin(payer,code,sha,persona,tool.title(),tool.inputLabel(),tool.delivery());
    }

    String place(OwnerScope owner,String id,Dispatch d) {
        String code=d.code(), sha=d.sha();
        pin(owner,d.payer(),d.persona(),code,sha);
        var actor=new Actor(d.payer(),owner.tenantId(),owner.clientId(),owner.ownerJiacn());
        var key=UUID.nameUUIDFromBytes((id+":"+d.nextAt()).getBytes(UTF_8)).toString();
        var end=Instant.ofEpochMilli(d.nextAt()).atZone(ToolSchedules.ZONE);
        var start=switch(d.period()) {
            case "DAILY" -> end.minusDays(1);
            case "WEEKLY" -> end.minusWeeks(1);
            case "MONTHLY" -> end.minusMonths(1);
            default -> throw new PositionSkillException(400,"INVALID_PERIOD");
        };
        // PublishedToolOrders supplies the tool's sealed delivery instructions. Only pass input data here.
        String request=SkillCanonicalJson.write(Map.of("input",d.input(),"period",d.period(),
                "from",start.toOffsetDateTime().toString(),"until",end.toOffsetDateTime().toString()));
        // place locks and rechecks the publication hash, then creates, quotes and assigns in this transaction.
        var receipt=orders.place(actor,code,key,sha,request,false,List.of(),true);
        require(receipt.priceWen()==0 && "auto".equals(receipt.acceptanceMode()) && sha.equals(receipt.publicationSha())
                && code.equals(receipt.code()) && receipt.taskId()!=null,409,"TOOL_UNAVAILABLE");
        return receipt.taskId();
    }

    private static boolean textMime(Object mime) { return "text/plain".equals(mime) || "text/markdown".equals(mime); }

    String readAccepted(OwnerScope owner,Pending p,Result r) throws IOException {
        if(!"accepted".equals(r.status()) || !"ADMITTED".equals(r.bootstrap()) || !"RESULT_COMMITTED".equals(r.step())
                || !"RESULT_COMMITTED".equals(r.link()) || r.execution()==null || r.output()==null || r.hash()==null
                || r.target()==null || r.conversation()==null) return null;
        var scope=new PersonalWorkspaceExecutionService.OwnerScope(owner.tenantId(),owner.clientId(),owner.ownerJiacn());
        var e=executions.get(scope,r.execution());
        if(e==null || !r.execution().equals(e.executionId()) || !p.taskId().equals(e.taskId()) || e.runId()==null
                || !r.target().equals(e.targetAgentId()) || !r.conversation().equals(e.conversationId())
                || !"CONVERSATION".equals(e.executionMode())
                || !("OUTPUT_COMMITTED".equals(e.state()) || "RESULT_COMMITTED".equals(e.state()))) return null;
        try(var output=executions.openConversationOutput(scope,r.execution(),e.runId(),r.output())) {
            if(!r.execution().equals(output.executionId()) || !r.output().equals(output.outputId())
                    || !r.hash().equals(output.sha256()) || !textMime(output.contentMimeType())
                    || output.byteLength()<=0 || output.byteLength()>MAX_BYTES) return null;
            byte[] bytes=output.content().readNBytes(MAX_BYTES+1);
            if(bytes.length!=output.byteLength()) return null;
            String text=UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return !text.isBlank() && r.hash().equals(hash(text)) ? text : null;
        }
    }
}
