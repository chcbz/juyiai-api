package cn.jia.agent.schedules;

import cn.jia.agent.mapper.ToolScheduleMapper;
import cn.jia.agent.messaging.VideoResultSkill;
import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import cn.jia.agent.service.ToolResultActions;
import cn.jia.agent.mapper.ToolScheduleMapper.*;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.ScheduleKey;
import cn.jia.task.scheduling.ScheduleService;
import cn.jia.task.service.TaskService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import cn.jia.task.scheduling.ScheduleRule;
import tools.jackson.databind.json.JsonMapper;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.position.PositionSkillService.hash;

@Service
@ConditionalOnProperty(name="cyf.task.scheduling.enabled", havingValue="true")
public class ToolSchedules {
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final String HANDLER = "agent.scheduled-tool";
    private final ToolScheduleMapper rows;
    private final ScheduleService scheduler;
    private final TaskService plans;
    private final FixedTenantAdmissionPolicy scope;
    private final ScheduledOrders matters;
    private final VideoResultSkill videos;

    private Fields bind(OwnerScope owner,String agent,Pin pin,Fields fields,Item original) {
        if(VideoResultSkill.KEY.equals(pin.resultSkill())) {
            var subject=new Scope(owner.tenantId(),owner.clientId(),owner.ownerJiacn(),agent);
            String mid=videos.boundMid(subject,pin.sha());
            if(original!=null) {
                var saved=ToolResultActions.decode(original.parametersJson());
                require(saved!=null && mid.equals(saved.get("mid")),409,"VIDEO_ACCOUNT_CHANGED");
            }
            var args=fields.parameters();
            require(args!=null && "PUBLIC".equals(args.get("publish")),400,"CONSENT_REQUIRED");
            require(!args.containsKey("mid") || mid.equals(args.get("mid")),409,"VIDEO_ACCOUNT_CHANGED");
            var bound=new java.util.HashMap<>(args);
            bound.put("mid",mid);
            fields=new Fields(fields.input(),fields.period(),fields.endDate(),bound,fields.rule());
        }
        ToolResultActions.validate(pin.resultSkill(),fields.parameters());
        return fields;
    }

    public ToolSchedules(ToolScheduleMapper rows, ScheduleService scheduler, TaskService plans,
                         FixedTenantAdmissionPolicy scope, ScheduledOrders matters, VideoResultSkill videos) {
        this.videos=videos;
        this.matters=matters;
        this.rows=rows; this.scheduler=scheduler; this.plans=plans; this.scope=scope;
    }

    public record Page(List<Item> items, List<Reminder> reminders) {}
    public record Catalog(List<ScheduledOrders.Tool> items) {}

    private String persona(OwnerScope s,String agent) {
        require(clean(agent,128),400,"INVALID_AGENT");
        String persona=rows.persona(s.tenantId(),s.clientId(),s.ownerJiacn(),agent);
        require(persona!=null,403,"AGENT_REQUIRED");
        return persona;
    }

    public String resolve(OwnerScope s,String persona) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        require(clean(persona,64),400,"INVALID_AGENT");
        var matches=rows.agents(s,persona);
        require(matches.size()==1,403,"AGENT_REQUIRED");
        return matches.getFirst();
    }
    public Catalog tools(OwnerScope s,String agent) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        return new Catalog(matters.catalog(s,persona(s,agent)));
    }
    public Page list(OwnerScope s) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        var items=rows.list(s);
        return new Page(items,rows.reminders(s));
    }

    public record History(List<Occurrence> items,String nextCursor,boolean hasMore) {}
    public History history(OwnerScope owner,String planId,String cursor) {return history(owner,planId,cursor,null);}
    public History history(OwnerScope owner,String planId,String cursor,String filter) {
        scope.requireAdmitted(owner.tenantId(),owner.clientId());
        require(planId.startsWith("t_") && planId.length()==38,404,"RESOURCE_NOT_FOUND");
        String id=planId.substring(2);
        require(rows.receipt(owner,id)!=null,404,"RESOURCE_NOT_FOUND");
        require(cursor==null || cursor.matches("[a-f0-9-]{36}"),400,"INVALID_CURSOR");
        var page=rows.filteredHistory(owner,id,cursor,filter);
        boolean more=page.size()>20;
        return new History(more?page.subList(0,20):page,more?page.get(19).id():null,more);
    }
    public Source source(OwnerScope owner,String taskId) {
        scope.requireAdmitted(owner.tenantId(),owner.clientId());
        require(clean(taskId,100),400,"INVALID_TASK");
        return rows.source(owner,taskId);
    }

    private static final JsonMapper JSON=JsonMapper.builder().build();
    static Map<String,Object> decode(String json) {
        return json==null ? null : JSON.readValue(json,new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
    }
    static ScheduleRule compile(String period,String end,Map<String,Object> rule) {
        if(rule!=null) return ScheduleRule.parse(rule);
        var legacy=new java.util.HashMap<String,Object>();
        legacy.put("mode","CALENDAR"); legacy.put("start","1970-01-01T00:00");
        legacy.put("times",List.of("09:00"));
        legacy.put("unit",switch(period==null?"":period) {
            case "DAILY" -> "DAYS";
            case "WEEKLY" -> "WEEKS";
            case "MONTHLY" -> "MONTHS";
            default -> throw new PositionSkillException(400,"INVALID_PERIOD");
        });
        if(!period.equals("DAILY")) legacy.put("days",List.of(1));
        if(end!=null) legacy.put("endDate",end);
        return ScheduleRule.parse(legacy);
    }
    static long next(String period,long now) {
        return compile(period,null,null).calculator().next(now,0);
    }
    public List<String> preview(OwnerScope owner,Map<String,Object> rule,String id) {
        scope.requireAdmitted(owner.tenantId(),owner.clientId());
        require(rule!=null,400,"INVALID_RULE");
        long completed=0;
        if(id!=null) {
            var item=rows.find(owner,id);
            require(item!=null,409,"SUBSCRIPTION_CONFLICT");
            completed=item.completed();
        }
        var schedule=ScheduleRule.parse(rule);
        return schedule.calculator().preview(System.currentTimeMillis(),completed).stream()
                .map(at -> Instant.ofEpochMilli(at).atZone(schedule.zone()).toOffsetDateTime().toString()).toList();
    }

    static long endExclusive(String end) {
        require(end!=null && end.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"),400,"INVALID_END_DATE");
        try { return LocalDate.parse(end).plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli(); }
        catch (DateTimeException ex) { throw new PositionSkillException(400,"INVALID_END_DATE"); }
    }

    static boolean clean(String text,int max) {
        return text!=null && !text.isBlank() && text.length()<=max && text.equals(text.strip())
                && text.chars().noneMatch(Character::isISOControl);
    }
    static long validate(Fields f,long now) { return validate(f,now,0); }
    private static long validate(Fields f,long now,long completed) {
        require(f!=null && clean(f.input(),200),400,"INVALID_SUBSCRIPTION");
        if(f.rule()==null) endExclusive(f.endDate());
        Long due=compile(f.period(),f.endDate(),f.rule()).calculator().next(now,completed);
        require(due!=null,400,"NO_REMAINING_RUN");
        return due;
    }
    private static Fields storage(Fields f) {
        if(f==null || f.rule()==null) return f;
        require(f.period()==null && f.endDate()==null,400,"INVALID_RULE");
        return new Fields(f.input(),"RULE",String.valueOf(f.rule().getOrDefault("endDate","9999-12-31")),f.parameters(),f.rule());
    }

    static ScheduleKey key(OwnerScope s,String id) { return new ScheduleKey(s.clientId(),HANDLER,id,""); }

    @Transactional
    public void create(OwnerScope s,String payer,String id,String agent,String code,String publicationSha,Fields f) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        require(clean(id,36) && UUID.fromString(id).toString().equals(id) && clean(agent,128) && f!=null,400,"INVALID_SUBSCRIPTION");
        String persona=persona(s,agent);
        require(clean(code,24) && clean(publicationSha,64),400,"INVALID_TOOL");
        var identity=new java.util.ArrayList<Object>(java.util.Arrays.asList(payer,agent,code,publicationSha,f.input(),f.period(),f.endDate(),f.parameters()));
        if(f.rule()!=null) identity.add(f.rule());
        String digest=hash(cn.jia.agent.service.SkillCanonicalJson.write(identity));
        var old=rows.receipt(s,id);
        if(old!=null) {
            require(old.creationHash().equals(digest) && !old.state().equals("DELETED"),409,"SUBSCRIPTION_CONFLICT");
            return;
        }
        long now=System.currentTimeMillis(), due=validate(f,now);
        var pin=matters.pin(s,payer,persona,code,publicationSha);
        f=bind(s,agent,pin,f,null);
        require(rows.insert(s,id,agent,digest,storage(f),due,now,pin)==1,409,"SUBSCRIPTION_CONFLICT");
        scheduler.reschedule(key(s,id),due);
    }

    @Transactional
    public void change(OwnerScope s,String payer,String id,long revision,String action,Fields edit) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        Item row=rows.lock(s,id);
        require(row!=null && row.revision()==revision,409,"SUBSCRIPTION_CONFLICT");
        Pin pin=null;
        if (action.equals("edit") || action.equals("resume")) {
            pin=rows.pin(s,id);
            require(pin!=null && pin.payer().equals(payer),403,"AGENT_REQUIRED");
            require(pin.equals(matters.pin(s,payer,persona(s,row.agentId()),pin.code(),pin.sha())),409,"TOOL_UNAVAILABLE");
        }
        var f=new Fields(row.input(),row.period(),row.endDate(),cn.jia.agent.service.ToolResultActions.decode(row.parametersJson()),decode(row.ruleJson()));
        String state=row.state();
        Long due=null;
        switch(action) {
            case "delete" -> { state="DELETED"; f=new Fields("",row.period(),row.endDate(),null); }
            case "pause" -> { require(state.equals("ACTIVE"),409,"SUBSCRIPTION_CONFLICT"); state="PAUSED"; }
            case "resume" -> {
                require(state.equals("PAUSED"),409,"SUBSCRIPTION_CONFLICT");
                f=bind(s,row.agentId(),pin,f,row);
                due=validate(f,System.currentTimeMillis(),row.completed()); state="ACTIVE";
            }
            case "edit" -> {
                // A legacy form cannot safely replace a richer rule it has never displayed.
                require(row.ruleJson()==null || edit!=null && edit.rule()!=null,409,"SUBSCRIPTION_CONFLICT");
                long first=validate(edit,System.currentTimeMillis(),row.completed());
                f=storage(bind(s,row.agentId(),pin,edit,row));
                if(!state.equals("PAUSED")) { state="ACTIVE"; due=first; }
            }
            default -> throw new PositionSkillException(400,"INVALID_ACTION");
        }
        require(rows.change(s,id,revision,state,due,f)==1,409,"SUBSCRIPTION_CONFLICT");
        if(due==null) scheduler.cancel(key(s,id)); else scheduler.reschedule(key(s,id),due);
    }

    @Transactional
    public void cancelReminder(OwnerScope s,long id) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        require(rows.lockReminder(s,id)!=null,409,"REMINDER_CONFLICT");
        plans.cancel(id);
    }
}
