package cn.jia.agent.schedules;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.mapper.CommissionMapper;
import cn.jia.agent.mapper.CommissionMapper.*;
import cn.jia.agent.mapper.ToolScheduleMapper;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.agent.service.SkillCanonicalJson;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.ScheduleKey;
import cn.jia.task.scheduling.ScheduleRule;
import cn.jia.task.scheduling.ScheduleService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import java.time.*;
import java.util.*;
import static cn.jia.agent.position.PositionSkillService.hash;
import static cn.jia.agent.position.PositionSkillException.require;
import static cn.jia.agent.schedules.ToolSchedules.clean;

/** Text-only ordinary commissions. The application never accepts a client price, wallet ID or executable instruction. */
@Service
@ConditionalOnProperty(name={"cyf.task.scheduling.enabled","jia.agent.commissions.enabled"},havingValue="true")
public class CommissionPlans {
    static final String HANDLER="agent.commission";
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private final CommissionMapper rows;
    private final FixedTenantAdmissionPolicy process;
    private final ScheduleService scheduler;
    public CommissionPlans(CommissionMapper rows,FixedTenantAdmissionPolicy process,ScheduleService scheduler) {
        this.rows=rows; this.process=process; this.scheduler=scheduler;
    }
    public record Terms(String perRunWen,String monthlyWen,String zone,String throughDate) {}
    public record Template(String title,String instruction,String agentId,Map<String,String> capability,String acceptance) {}
    public record Consent(Boolean confirmed,Boolean autoAcceptance) {}
    public record Draft(Integer schemaVersion,Template template,Map<String,Object> rule,Terms spendingAuthorization,
                        String previewSha256,Consent consent,String revision,String expectedSpendVersion,String planId) {}
    public record RunPage(List<Run> items,String nextCursor,boolean hasMore) {}
    public record Control(String revision,String id,String version) {}
    public record Preview(String previewSha256,List<Long> points,Map<String,String> pricing,String acceptance,boolean eligible,List<String> reasons) {}
    public record Ack(String planId,String revision,String state,Long nextAt,long effectiveAt) {}
    public record Summary(String planId,String revision,String state,String pauseReason,Long nextAt,long completed,
                          Template template,Map<String,Object> rule,String spendId,String spendVersion) {}
    public record Detail(Summary plan,Terms spendingAuthorization,String status,String usedWen,String remainingWen) {}
    private record Prepared(Preview preview,String bindingSha,String digest,String template,String rule,long perRun,long monthly,long expires) {}

    static ScheduleKey key(OwnerScope s,String id) { return new ScheduleKey(s.clientId(),HANDLER,id,""); }
    OwnerScope scope(Actor a) {
        process.requireAdmitted(a.tenantId(),a.clientId());
        require("0".equals(a.tenantId()),403,"ACTION_FORBIDDEN");
        return new OwnerScope(a.tenantId(),a.clientId(),a.ownerJiacn());
    }
    private static String id(String ref) {
        require(ref!=null && ref.startsWith("c_") && ref.length()==38,404,"RESOURCE_NOT_FOUND");
        String id=ref.substring(2);
        require(UUID.fromString(id).toString().equals(id),404,"RESOURCE_NOT_FOUND");return id;
    }
    Plan lock(OwnerScope s,String payer,String ref) {
        var p=rows.lock(s,id(ref));
        require(p!=null && payer.equals(p.payer()),404,"RESOURCE_NOT_FOUND");return p;
    }
    static String canonical(Object value) {return SkillCanonicalJson.write(JSON.readValue(JSON.writeValueAsString(value),Object.class));}
    private static String version(long v) {return Long.toString(v);}
    private static Summary summary(Plan p) {
        return new Summary("c_"+p.id(),version(p.revision()),p.state(),p.reason(),p.nextAt(),p.completed(),
                JSON.readValue(p.templateJson(),Template.class),ToolSchedules.decode(p.ruleJson()),p.spendId(),version(p.spendVersion()));
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public RunPage history(Actor actor,String ref,String cursor) {return history(actor,ref,cursor,null);}
    public List<Notice> notices(Actor actor) {return rows.notices(scope(actor),actor.actorId());}
    public List<Material> materials(Actor actor) {return rows.materials(scope(actor));}
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public RunPage history(Actor actor,String ref,String cursor,String filter) {
        var s=scope(actor);var p=lock(s,actor.actorId(),ref);
        require(cursor==null || cursor.matches("[a-f0-9-]{36}"),400,"INVALID_CURSOR");
        var page=rows.history(s,actor.actorId(),p.id(),cursor,filter);
        boolean more=page.size()>20;
        return new RunPage(more?page.subList(0,20):page,more?page.get(19).id():null,more);
    }
    public ToolScheduleMapper.Source source(Actor actor,String task) {return rows.source(scope(actor),actor.actorId(),task);}
    public List<Summary> list(Actor a) {return rows.list(scope(a),a.actorId()).stream().map(CommissionPlans::summary).toList();}
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Detail detail(Actor actor,String ref) {
        var s=scope(actor);var p=lock(s,actor.actorId(),ref);var a=rows.lockAuthority(s,p);
        long now=System.currentTimeMillis();int month=CommissionDispatch.month(a.zone(),now);
        long used=CommissionDispatch.occupied(a,month,rows.allocations(s,p.id(),month));
        String through=Instant.ofEpochMilli(a.expires()-1).atZone(ZoneId.of(a.zone())).toLocalDate().toString();
        return new Detail(summary(p),new Terms(version(a.perRun()),version(a.monthly()),a.zone(),through),
                a.terminated()!=null?"REVOKED":now>=a.expires()?"EXPIRED":"ACTIVE",version(used),version(Math.max(0,a.monthly()-used)));
    }
    static String digest(OwnerScope s,String payer,String bindingSha,String template,String rule) {
        return hash(SkillCanonicalJson.write(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),payer,bindingSha,
                ToolSchedules.decode(template),ToolSchedules.decode(rule),bounded(template)?"BOUNDED_QUOTE_V1:WEN":"FIXED_FALLBACK:1:WEN:1")));
    }
    static boolean bounded(String template) {
        return "BOUNDED_QUOTE_V1".equals(JSON.readValue(template,Template.class).capability().get("priceMode"));
    }
    static Material resolve(CommissionMapper rows,OwnerScope scope,Map<String,String> cap) {
        require(cap!=null && "REQUEST".equals(cap.get("kind")),400,"INVALID_DRAFT");
        var allowed=new HashMap<String,String>();allowed.put("kind","REQUEST");
        if(cap.containsKey("priceMode"))allowed.put("priceMode","BOUNDED_QUOTE_V1");
        String id=cap.get("fileId");
        if(id!=null) {
            require(clean(id,100),400,"INVALID_DRAFT");
            allowed.put("inputMode","LATEST_TEXT");allowed.put("fileId",id);
        }
        require(allowed.equals(cap),400,"INVALID_DRAFT");
        if(id==null)return null;
        var file=rows.material(scope,id);
        require(file!=null && id.equals(file.fileId()),422,"MATERIAL_UNAVAILABLE");return file;
    }
    static long positive(String text) {
        require(text!=null && text.matches("[1-9][0-9]{0,18}"),400,"INVALID_LIMIT");return Long.parseLong(text);
    }
    private Prepared prepare(OwnerScope s,String payer,Plan p,Draft d) {
        var t=d.template();var r=d.rule();var a=d.spendingAuthorization();
        require(Integer.valueOf(1).equals(d.schemaVersion()) && t!=null && r!=null && clean(t.title(),200)
                && clean(t.agentId(),100) && t.instruction()!=null && !t.instruction().isBlank() && t.instruction().length()<=20000
                && "MANUAL".equals(t.acceptance()),400,"INVALID_DRAFT");
        resolve(rows,s,t.capability());
        require("SKIP".equals(r.get("misfire")) && "Asia/Shanghai".equals(r.get("zone")) &&
                ("ONCE".equals(r.get("mode")) || ("CALENDAR".equals(r.get("mode")) && List.of("DAYS","WEEKS","MONTHS").contains(r.get("unit"))
                && r.get("times") instanceof List<?> times && times.size()==1 && (!r.containsKey("days") || r.get("days") instanceof List<?> days && days.size()==1))),400,"INVALID_RULE");
        if("ONCE".equals(r.get("mode")) && !r.containsKey("endDate")) {
            require(r.get("start") instanceof String start && start.length()==16,400,"INVALID_RULE");
            r=new LinkedHashMap<>(r);r.put("endDate",((String)r.get("start")).substring(0,10));
        }
        var rule=ScheduleRule.parse(r);
        var bindingSha=rows.binding(s,t.agentId());
        require(bindingSha!=null,403,"AGENT_REQUIRED");
        if(p!=null) {
            require(("ACTIVE".equals(p.state()) || "PAUSED".equals(p.state())) && p.agent().equals(t.agentId()) && p.bindingSha().equals(bindingSha)
                    && version(p.revision()).equals(d.revision()) && version(p.spendVersion()).equals(d.expectedSpendVersion()),409,"REVISION_CONFLICT");
        } else require(d.revision()==null && d.expectedSpendVersion()==null && d.planId()==null,400,"INVALID_DRAFT");
        var points=rule.calculator().preview(System.currentTimeMillis(),p==null?0:p.completed());
        require(!points.isEmpty(),422,"NO_REMAINING_RUN");
        var template=canonical(t);var ruleJson=canonical(r);var digest=digest(s,payer,bindingSha,template,ruleJson);
        long per=0,monthly=0,expires=0;
        if(a!=null) {
            require("Asia/Shanghai".equals(a.zone()),400,"INVALID_RULE");
            per=positive(a.perRunWen());monthly=positive(a.monthlyWen());expires=ToolSchedules.endExclusive(a.throughDate());
            require(per<=monthly && expires>points.getFirst(),422,"INVALID_LIMIT");
        }
        if(a!=null) {
            long cutoff=expires;
            points=points.stream().filter(ms->ms<cutoff).toList();
        }
        var sha=hash(canonical(Arrays.asList(digest,points.getFirst(),a,d.planId(),d.revision(),d.expectedSpendVersion())));
        var price=bounded(template)?Map.of("kind","AT_DISPATCH","currency","WEN","basisRef","BOUNDED_QUOTE_V1"):Map.of("kind","ESTIMATE","currency","WEN","amountWen","1","basisRef","FIXED_FALLBACK_V1");
        return new Prepared(new Preview(sha,points,price,"MANUAL",a!=null,a==null?List.of("SPEND_REQUIRED"):List.of()),bindingSha,digest,template,ruleJson,per,monthly,expires);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Preview preview(Actor actor,Draft d) {
        var s=scope(actor);var p=d.planId()==null?null:lock(s,actor.actorId(),d.planId());
        return prepare(s,actor.actorId(),p,d).preview();
    }
    private record Command(String operation,String resource,String key,String input) {}
    private static Command command(Actor actor,String op,String ref,String key,Object body) {
        require(clean(key,100),400,"INVALID_KEY");
        return new Command("COMMISSION_"+op,ref,hash(key),hash(canonical(List.of(actor.actorId(),body))));
    }
    private Ack replay(OwnerScope s,Command c) {
        var rec=rows.receipt(s,c.operation(),c.resource(),c.key());if(rec==null)return null;
        require(c.input().equals(rec.inputHash()),409,"IDEMPOTENCY_CONFLICT");return JSON.readValue(rec.resultJson(),Ack.class);
    }
    private Ack commit(OwnerScope s,Command c,String id,long revision,String state,Long next,long now) {
        var ack=new Ack("c_"+id,version(revision),state,next,now);
        rows.receiptOf(s,c.operation(),c.resource(),c.key(),c.input(),canonical(ack),now);
        if(next==null)scheduler.cancel(key(s,id));else scheduler.reschedule(key(s,id),next);
        return ack;
    }
    @Transactional(isolation=Isolation.READ_COMMITTED,rollbackFor=Exception.class)
    public Ack save(Actor actor,String ref,String key,Draft d) {
        var s=scope(actor);String payer=actor.actorId();
        require(Objects.equals(d.planId(),ref),400,"INVALID_DRAFT");
        var cmd=command(actor,ref==null?"CREATE":"EDIT",ref==null?"plans":ref,key,d);
        var prior=ref==null?null:lock(s,payer,ref);
        var replay=replay(s,cmd);if(replay!=null)return replay;
        require(d.consent()!=null && Boolean.TRUE.equals(d.consent().confirmed()) && Boolean.FALSE.equals(d.consent().autoAcceptance()),422,"CONSENT_REQUIRED");
        var b=prepare(s,payer,prior,d);
        require(b.preview().eligible(),422,"SPEND_REQUIRED");
        require(b.preview().previewSha256().equals(d.previewSha256()),409,"PREVIEW_CHANGED");
        String id=prior==null?UUID.randomUUID().toString():prior.id();
        String aid=prior==null?UUID.randomUUID().toString():prior.spendId();
        long v=prior==null?1:Math.addExact(prior.spendVersion(),1);
        long now=System.currentTimeMillis();String state=prior==null?"ACTIVE":prior.state();
        Long next="ACTIVE".equals(state)?b.preview().points().getFirst():null;
        var a=new Authority(aid,v,id,payer,b.digest(),"WEN",b.perRun(),b.monthly(),d.spendingAuthorization().zone(),now,b.expires(),null);
        var p=new Plan(id,s.ownerJiacn(),payer,d.template().agentId(),b.bindingSha(),prior==null?1:prior.revision(),state,null,
                b.template(),b.rule(),b.digest(),aid,v,next,prior==null?0:prior.completed());
        if(prior==null)rows.create(s,p,now);
        else {
            var old=rows.lockAuthority(s,prior);
            require(old!=null && old.zone().equals(a.zone()) && old.payer().equals(payer),409,"SPEND_VERSION_CONFLICT");
            int month=CommissionDispatch.month(a.zone(),now);
            require(CommissionDispatch.occupied(a,month,rows.allocations(s,id,month))<=a.monthly(),422,"MONTH_LIMIT");
            if(old.terminated()==null)require(rows.terminate(s,prior,now,"REPLACED")==1,409,"SPEND_VERSION_CONFLICT");
            require(rows.move(s,p,state,null,next,p.completed(),now,v)==1,409,"REVISION_CONFLICT");
        }
        rows.authorize(s,a,cmd.key());
        require(next==null || next>System.currentTimeMillis(),409,"PREVIEW_CHANGED");
        return commit(s,cmd,id,prior==null?1:prior.revision()+1,state,next,now);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED,rollbackFor=Exception.class)
    public Ack control(Actor actor,String ref,String key,String action,Control body) {
        var s=scope(actor);var p=lock(s,actor.actorId(),ref);
        var cmd=command(actor,action,ref,key,body);var replay=replay(s,cmd);if(replay!=null)return replay;
        boolean revoke="revoke".equals(action);
        if(revoke)require(p.spendId().equals(body.id()) && version(p.spendVersion()).equals(body.version()),409,"SPEND_VERSION_CONFLICT");
        else require(version(p.revision()).equals(body.revision()),409,"REVISION_CONFLICT");
        require(!"DELETED".equals(p.state()),409,"REVISION_CONFLICT");
        var a=rows.lockAuthority(s,p);long now=System.currentTimeMillis();String state;Long next=null;
        switch(action) {
            case "revoke", "delete" -> {
                if(revoke)require(a.terminated()==null,409,"SPEND_VERSION_CONFLICT");
                if(a.terminated()==null)require(rows.terminate(s,p,now,revoke?"REVOKED":"DELETED")==1,409,"SPEND_VERSION_CONFLICT");
                state=revoke?("ENDED".equals(p.state())?"ENDED":"PAUSED"):"DELETED";
            }
            case "pause" -> {require("ACTIVE".equals(p.state()),409,"REVISION_CONFLICT");state="PAUSED";}
            case "resume" -> {
                require("PAUSED".equals(p.state()),409,"REVISION_CONFLICT");CommissionDispatch.validate(p,a,now);
                require(p.bindingSha().equals(rows.binding(s,p.agent())),403,"AGENT_REQUIRED");
                next=ScheduleRule.parse(ToolSchedules.decode(p.ruleJson())).calculator().next(now,p.completed());
                require(next!=null && next<a.expires(),422,"NO_REMAINING_RUN");state="ACTIVE";
            }
            default -> throw new IllegalArgumentException();
        }
        require(rows.move(s,p,state,revoke?"SPEND_REVOKED":null,next,p.completed(),now,p.spendVersion())==1,409,"REVISION_CONFLICT");
        return commit(s,cmd,p.id(),p.revision()+1,state,next,now);
    }
}
