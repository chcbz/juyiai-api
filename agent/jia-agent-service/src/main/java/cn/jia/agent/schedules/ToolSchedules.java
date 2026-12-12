package cn.jia.agent.schedules;

import cn.jia.agent.mapper.ToolScheduleMapper;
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
import java.time.temporal.TemporalAdjusters;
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
    private final ScheduleDelivery gateway;

    public ToolSchedules(ToolScheduleMapper rows, ScheduleService scheduler, TaskService plans,
                         FixedTenantAdmissionPolicy scope, ScheduleDelivery gateway,ScheduledOrders matters) {
        this.matters=matters;
        this.rows=rows; this.scheduler=scheduler; this.plans=plans; this.scope=scope; this.gateway=gateway;
    }

    public record Page(List<Item> items, List<Reminder> reminders, boolean deliveryConfigured,String wechatContact) {}
    public record Catalog(List<ScheduledOrders.Tool> items, String wechatContact) {}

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
        return new Catalog(matters.catalog(s,persona(s,agent)),gateway.wechatContact());
    }
    public Page list(OwnerScope s) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        var items=rows.list(s);
        return new Page(items,rows.reminders(s),items.stream().allMatch(item->gateway.configured(item.channel())),gateway.wechatContact());
    }

    static long next(String period, long now) {
        var local = Instant.ofEpochMilli(now).atZone(ZONE);
        var date = local.toLocalDate();
        if (local.getHour()>=9) date=date.plusDays(1);
        var due = switch(period) {
            case "DAILY" -> date;
            case "WEEKLY" -> date.with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
            case "MONTHLY" -> date.getDayOfMonth()==1 ? date : date.with(TemporalAdjusters.firstDayOfNextMonth());
            default -> throw new PositionSkillException(400,"INVALID_PERIOD");
        };
        return due.atTime(9,0).atZone(ZONE).toInstant().toEpochMilli();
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
    static long validate(Fields f,long now) {
        require(f!=null && clean(f.input(),200) && f.period()!=null && f.channel()!=null,400,"INVALID_SUBSCRIPTION");
        String account=f.account();
        require(clean(account,254) && switch(f.channel()) {
            case "EMAIL" -> account.matches("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+");
            case "SMS" -> account.matches("\\+?[1-9][0-9]{6,14}");
            case "WECHAT" -> account.matches("[A-Za-z0-9_-]{1,64}");
            default -> false;
        },400,"INVALID_ACCOUNT");
        long due=next(f.period(),now);
        require(due<endExclusive(f.endDate()),400,"NO_REMAINING_RUN");
        return due;
    }

    static ScheduleKey key(OwnerScope s,String id) { return new ScheduleKey(s.clientId(),HANDLER,id,""); }

    @Transactional
    public void create(OwnerScope s,String payer,String id,String agent,String code,String publicationSha,Fields f) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        require(clean(id,36) && UUID.fromString(id).toString().equals(id) && clean(agent,128) && f!=null,400,"INVALID_SUBSCRIPTION");
        String persona=persona(s,agent);
        require(clean(code,24) && clean(publicationSha,64),400,"INVALID_TOOL");
        String digest=hash(cn.jia.agent.service.SkillCanonicalJson.write(java.util.Arrays.asList(payer,agent,code,publicationSha,f.input(),f.period(),f.endDate(),f.channel(),f.account())));
        var old=rows.receipt(s,id);
        if(old!=null) {
            require(old.creationHash().equals(digest) && !old.state().equals("DELETED"),409,"SUBSCRIPTION_CONFLICT");
            return;
        }
        long now=System.currentTimeMillis(), due=validate(f,now);
        require(rows.insert(s,id,agent,digest,f,due,now,matters.pin(s,payer,persona,code,publicationSha))==1,409,"SUBSCRIPTION_CONFLICT");
        scheduler.reschedule(key(s,id),due);
    }

    @Transactional
    public void change(OwnerScope s,String payer,String id,long revision,String action,Fields edit) {
        scope.requireAdmitted(s.tenantId(),s.clientId());
        Item row=rows.lock(s,id);
        require(row!=null && row.revision()==revision,409,"SUBSCRIPTION_CONFLICT");
        if (action.equals("edit") || action.equals("resume")) {
            var pin=rows.pin(s,id);
            require(pin!=null && pin.payer().equals(payer),403,"AGENT_REQUIRED");
            require(pin.equals(matters.pin(s,payer,persona(s,row.agentId()),pin.code(),pin.sha())),409,"TOOL_UNAVAILABLE");
        }
        var f=new Fields(row.input(),row.period(),row.endDate(),row.channel(),row.account());
        String state=row.state();
        Long due=null;
        switch(action) {
            case "delete" -> { state="DELETED"; f=new Fields("",row.period(),row.endDate(),row.channel(),""); }
            case "pause" -> { require(state.equals("ACTIVE"),409,"SUBSCRIPTION_CONFLICT"); state="PAUSED"; }
            case "resume" -> {
                require(state.equals("PAUSED"),409,"SUBSCRIPTION_CONFLICT");
                due=validate(f,System.currentTimeMillis()); state="ACTIVE";
            }
            case "edit" -> {
                long first=validate(edit,System.currentTimeMillis()); f=edit;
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
