package cn.jia.agent.schedules;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import cn.jia.agent.mapper.ActionProposalMapper;
import cn.jia.agent.mapper.ActionProposalMapper.Card;
import cn.jia.agent.mapper.CommissionMapper;
import cn.jia.agent.mapper.ToolScheduleMapper.Source;
import cn.jia.agent.position.PositionSkillException;
import cn.jia.agent.schedules.CommissionPlans.*;
import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import cn.jia.chat.service.WorkspaceConversationAccessService;
import cn.jia.chat.service.WorkspaceConversationAccessService.ConversationView;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import static cn.jia.agent.position.PositionSkillService.hash;
import static cn.jia.agent.position.PositionSkillException.require;

/** User-initiated text proposals only. No runtime command, implicit consent or shared-message mutation. */
@Service
@ConditionalOnProperty(name={"cyf.task.scheduling.enabled","jia.agent.commissions.enabled"},havingValue="true")
@Transactional(isolation=Isolation.READ_COMMITTED,rollbackFor=Exception.class)
public class ConversationProposals {
    private final WorkspaceConversationAccessService access;
    private final ActionProposalMapper cards;
    private final CommissionMapper rows;
    private final CommissionPlans plans;
    public ConversationProposals(WorkspaceConversationAccessService access,ActionProposalMapper cards,CommissionMapper rows,CommissionPlans plans) {
        this.access=access;this.cards=cards;this.rows=rows;this.plans=plans;
    }
    public record Request(String generation,String messageId,String kind,String id,String version,Draft draft) {}
    public record View(String id,String messageId,String kind,String version,String state,String result) {}
    public record Context(String generation,List<String> agents,boolean reschedule,List<View> items) {}
    public record Suggested(String generation,List<String> agents,boolean reschedule,List<View> items,ScheduleSuggestion suggestion) {}
    public record Open(View card,String instruction,Detail detail) {}
    public record Review(View card,Preview preview) {}
    private static final String CREATE="COMMISSION_CREATE", EDIT="COMMISSION_RESCHEDULE";
    private static View view(Card v) {
        var state=v.expires()<=System.currentTimeMillis() && Set.of("READY","DRAFT").contains(v.state())?"EXPIRED":v.state();
        return new View(v.id(),v.message(),v.kind(),Long.toString(v.version()),state,v.result());
    }
    public Object handle(Actor actor,String chat,String action,Request request) {
        var s=plans.scope(actor);
        var scope=new WorkspaceConversationAccessService.Scope(s.tenantId(),s.clientId(),s.ownerJiacn());
        try {
            return access.withLockedAccessible(scope,chat,c->locked(s,actor,c,action,request));
        } catch(IllegalStateException denied) {
            if(!"Workspace conversation is unavailable".equals(denied.getMessage()))throw denied;
            throw new PositionSkillException(404,"RESOURCE_NOT_FOUND");
        }
    }
    private Object locked(OwnerScope s,Actor actor,ConversationView c,String action,Request r) {
        String chat=c.conversationId(),user=actor.actorId();long generation=c.lifecycleGeneration();
        // Count participants before filtering bindings: a group can have only one bound member.
        boolean ordinary = "private".equals(c.scopeType()) && c.taskId()==null
                || "bounty".equals(c.scopeType()) && c.taskId()!=null;
        require(ordinary && c.targetAgentIds().size()==1 && !WorkspaceConversationAccessService.reserved(c.scopeKey()),404,"RESOURCE_NOT_FOUND");
        // Match discussion finalization: always lock the persona binding before the task.
        var agents=c.targetAgentIds().stream().filter(id->rows.binding(s,id)!=null).toList();
        require(!agents.isEmpty(),404,"RESOURCE_NOT_FOUND");
        Source source=null;
        if(c.taskId()!=null) {
            String state=cards.task(s,c.taskId());
            require(state!=null && Set.of("open","assigned","running","in_progress","reviewing").contains(state),404,"RESOURCE_NOT_FOUND");
            source=plans.source(actor,c.taskId());
        }
        boolean editable=source!=null && !source.deleted();
        if("resolve".equals(action) || "suggest".equals(action)) {
            var items=cards.cards(s,user,chat,generation).stream().map(ConversationProposals::view).toList();
            if("resolve".equals(action))return new Context(Long.toString(generation),agents,editable,items);
            var latest=cards.latest(s,chat,generation,agents.getFirst());
            var hint=latest==null?null:ScheduleSuggestion.fromFinal(latest,editable);
            if(hint!=null && cards.lock(s,user,chat,generation,hint.messageId(),hint.kind())!=null)hint=null;
            if(hint!=null && EDIT.equals(hint.kind())) {
                var plan=plans.lock(s,user,source.planId());
                if(!agents.contains(plan.agent()) || !Set.of("ACTIVE","PAUSED").contains(plan.state()))hint=null;
            }
            return new Suggested(Long.toString(generation),agents,editable,items,hint);
        }
        require(r!=null && Long.toString(generation).equals(r.generation()) && r.messageId()!=null && r.messageId().matches("[1-9][0-9]{0,18}")
                && (CREATE.equals(r.kind()) || EDIT.equals(r.kind())),400,"INVALID_DRAFT");
        boolean edit=EDIT.equals(r.kind());
        String text=cards.message(s,chat,Long.parseLong(r.messageId()));
        require(text!=null && !text.isBlank() && text.length()<=20000,404,"RESOURCE_NOT_FOUND");
        String digest=hash(CommissionPlans.canonical(List.of(c.scopeKey(),c.targetAgentIds(),text)));
        Card card=cards.lock(s,user,chat,generation,r.messageId(),r.kind());
        if(card==null) {
            require("open".equals(action),404,"RESOURCE_NOT_FOUND");
            require(!edit || editable,409,"REVISION_CONFLICT");
            var p=edit?plans.detail(actor,source.planId()).plan():null;
            if(edit)require(agents.contains(p.template().agentId()) && !p.state().equals("ENDED"),409,"REVISION_CONFLICT");
            card=new Card(UUID.randomUUID().toString(),r.messageId(),r.kind(),digest,edit?p.planId():null,edit?p.revision():null,
                    1,"DRAFT",null,null,null,System.currentTimeMillis()+86400000);
            cards.insert(s,user,chat,generation,card);
        }
        require(card.source().equals(digest),409,"REVISION_CONFLICT");
        if("CONFIRMED".equals(card.state()) && "confirm".equals(action)) {
            require(card.id().equals(r.id()) && card.command().equals(hash(CommissionPlans.canonical(r))),409,"IDEMPOTENCY_CONFLICT");
            return plans.save(actor,card.target(),"proposal-"+card.id(),r.draft());
        }
        if("open".equals(action) && !Set.of("READY","DRAFT").contains(view(card).state()))return new Open(view(card),null,null);
        require(card.expires()>System.currentTimeMillis() && Set.of("READY","DRAFT").contains(card.state()),409,"REVISION_CONFLICT");
        if(!"open".equals(action))require(card.id().equals(r.id()) && Long.toString(card.version()).equals(r.version()),409,"REVISION_CONFLICT");
        if("cancel".equals(action))return update(s,user,chat,generation,card,"CANCELLED",null,null,null);
        require(!edit || editable && card.target().equals(source.planId()),409,"REVISION_CONFLICT");
        Detail detail=edit?plans.detail(actor,card.target()):null;
        if(edit)require(card.revision().equals(detail.plan().revision()) && agents.contains(detail.plan().template().agentId()),409,"REVISION_CONFLICT");
        if("open".equals(action))return new Open(view(card),edit?null:text,detail);
        Draft draft=r.draft();
        require(draft!=null && draft.template()!=null && agents.contains(draft.template().agentId()) && Objects.equals(card.target(),draft.planId())
                && Objects.equals(card.revision(),draft.revision()),409,"REVISION_CONFLICT");
        if("revise".equals(action)) {
            var preview=plans.preview(actor,draft);
            require(preview.eligible(),422,"SPEND_REQUIRED");
            return new Review(update(s,user,chat,generation,card,"READY",preview.previewSha256(),null,null),preview);
        }
        require("confirm".equals(action) && "READY".equals(card.state()) && card.preview().equals(draft.previewSha256()),409,"PREVIEW_CHANGED");
        var ack=plans.save(actor,card.target(),"proposal-"+card.id(),draft);
        require(card.expires()>System.currentTimeMillis(),409,"REVISION_CONFLICT");
        update(s,user,chat,generation,card,"CONFIRMED",card.preview(),hash(CommissionPlans.canonical(r)),ack.planId());
        return ack;
    }
    private View update(OwnerScope s,String user,String chat,long generation,Card v,String state,String preview,String command,String result) {
        require(cards.move(s,user,chat,generation,v,state,preview,command,result)==1,409,"REVISION_CONFLICT");
        return new View(v.id(),v.message(),v.kind(),Long.toString(v.version()+1),state,result);
    }
}
