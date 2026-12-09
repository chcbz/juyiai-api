package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp;
import cn.jia.chat.service.TaskActivityChanged;
import cn.jia.core.entity.ProtocolMessage;
import cn.jia.core.filter.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** Tool-owner presentation stream, not the agent workspace's acting-agent replay stream. */
@RestController
@RequestMapping("/agent/tool-orders/{code}/{taskId}/events")
public class ToolOrderActivityController {
    private final JdbcTemplate db;
    private final PublishedToolOrders orders;
    private static final class Channel { final Sinks.Many<Long> wakes=Sinks.many().replay().latest(); long seq; int refs; }
    private final ConcurrentHashMap<TaskActivityChanged,Channel> channels=new ConcurrentHashMap<>();
    ToolOrderActivityController(JdbcTemplate db, PublishedToolOrders orders){this.db=db;this.orders=orders;}
    @TransactionalEventListener(fallbackExecution=true)
    public void changed(TaskActivityChanged key){
        channels.computeIfPresent(key,(k,c)->{c.wakes.tryEmitNext(++c.seq);return c;});
    }
    @TransactionalEventListener(fallbackExecution=true)
    public void replied(TaskActivityChanged.PublicReply reply){
        if(channels.keySet().stream().noneMatch(k->k.tenantId().equals(reply.tenant()) && k.clientId().equals(reply.client()) && k.ownerJiacn().equals(reply.owner())))return;
        db.queryForList("""
            SELECT task_id FROM agent_task_bounty_bootstrap_outbox WHERE tenant_id=? AND client_id=? AND owner_jiacn=?
             AND admitted_conversation_id=? AND admitted_request_id=? AND source_business_action_id LIKE 'ASSIGN_AND_START:fixed-tool-%'
            """,String.class,reply.tenant(),reply.client(),reply.owner(),reply.conversation(),reply.request())
            .forEach(task->changed(new TaskActivityChanged(reply.tenant(),reply.client(),reply.owner(),task)));
    }
    @ExceptionHandler(cn.jia.agent.position.PositionSkillException.class)
    public org.springframework.http.ResponseEntity<Void> denied(cn.jia.agent.position.PositionSkillException e){return org.springframework.http.ResponseEntity.status(e.status()).build();}
    @ExceptionHandler(cn.jia.agent.hosting.HostingRentApplicationException.class)
    public org.springframework.http.ResponseEntity<Void> unauthorized(cn.jia.agent.hosting.HostingRentApplicationException e){return org.springframework.http.ResponseEntity.status(e.status()).build();}
    @GetMapping(produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<ProtocolMessage<Map<String,Object>>>> subscribe(Authentication auth,@PathVariable String code,@PathVariable String taskId,HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response){
        var actor=HostingRentHttp.actor(auth);
        orders.read(actor,code,taskId); // Includes payer, owner, tenant and client; no subscriber before authorization.
        var scope=new TaskActivityChanged(actor.tenantId(),actor.clientId(),actor.ownerJiacn(),taskId);
        var rid=RequestIdFilter.current(request);
        response.setHeader("Cache-Control","private, no-store");response.setHeader("X-Accel-Buffering","no");
        return Flux.defer(()->{
            var c=channels.compute(scope,(k,old)->{var channel=old==null?new Channel():old;channel.refs++;return channel;});
            var serial=new AtomicLong();
            var messages=c.wakes.asFlux().onBackpressureLatest().startWith(0L)
                .concatMap(n->Mono.fromCallable(()->snapshot(actor,code,taskId)).subscribeOn(Schedulers.boundedElastic()),1)
                .distinctUntilChanged().map(data->{var rev=Long.toString(serial.incrementAndGet());var body=new java.util.HashMap<>(data);body.put("revision",rev);
                    var id="task:"+taskId+":"+rev;return ServerSentEvent.builder(ProtocolMessage.event(rid,"task.activity",id,(Map<String,Object>)body)).event("task.activity").id(id).build();})
                .takeUntil(frame->List.of("RESULT_READY","ACCEPTED","ACCEPT_FAILED","FAILED","CANCELLED").contains(frame.data().data().get("phase")));
            return messages.publish(shared->Flux.merge(shared,Flux.interval(Duration.ofSeconds(25)).onBackpressureDrop()
                .map(t->ServerSentEvent.<ProtocolMessage<Map<String,Object>>>builder().comment("keepalive").build()).takeUntilOther(shared.ignoreElements())))
                .doFinally(end->channels.computeIfPresent(scope,(k,ch)->--ch.refs==0?null:ch));
        });
    }
    private Map<String,Object> snapshot(HostingRentHttp.Actor a,String code,String task){
        var rows=db.query("""
            SELECT o.acceptance_status,s.state,b.admitted_conversation_id,o.activity_waiting,b.status,
              (SELECT LEFT(JSON_UNQUOTE(JSON_EXTRACT(e.payload_json,'$.content')),240) FROM chat_conversation_event e
                WHERE e.tenant_id=b.tenant_id AND e.client_id=b.client_id AND e.owner_jiacn=b.owner_jiacn AND e.conversation_id=b.admitted_conversation_id
                AND e.request_id=b.admitted_request_id AND e.event_type='agent_message' AND e.occurred_at>=o.activity_changed_at
                AND JSON_UNQUOTE(JSON_EXTRACT(e.payload_json,'$.senderType'))='agent' ORDER BY e.event_sequence DESC LIMIT 1)
            FROM agent_quick_tool_order o
            LEFT JOIN agent_task_bounty_bootstrap_outbox b ON b.task_id=BINARY o.task_id AND b.tenant_id=BINARY o.tenant_id AND b.client_id=BINARY o.client_id AND b.owner_jiacn=BINARY o.owner_jiacn AND b.source_business_action_id=CONCAT('ASSIGN_AND_START:fixed-tool-',o.operation_sha)
            LEFT JOIN chat_interaction_step s ON s.task_id=b.task_id AND s.tenant_id=b.tenant_id AND s.client_id=b.client_id AND s.owner_jiacn=b.owner_jiacn AND s.conversation_id=b.admitted_conversation_id AND s.request_id=b.admitted_request_id AND s.assignment_revision=b.assignment_revision AND s.grant_id=b.grant_id AND s.step_number=1
            WHERE o.tenant_id=? AND o.client_id=? AND o.owner_jiacn=? AND o.payer=? AND o.code=? AND o.task_id=?
            """,(rs,n)->{
            String status=rs.getString(1),state=rs.getString(2),conv=rs.getString(3), phase;
            phase=phase(status,state,conv,rs.getBoolean(4),rs.getString(5));
            var view=new java.util.HashMap<String,Object>();view.put("taskId",task);view.put("phase",phase);if("RUNNING".equals(phase) && rs.getString(6)!=null)view.put("reply",rs.getString(6));if(conv!=null)view.put("conversationId",conv);return (Map<String,Object>)view;
        },a.tenantId(),a.clientId(),a.ownerJiacn(),a.actorId(),code,task);
        if(rows.size()!=1)throw new IllegalStateException("Task activity unavailable");return rows.getFirst();
    }
    static String phase(String status,String state,String conv,boolean waiting,String bootstrap){
            if("accepted".equals(status))return "ACCEPTED";
            else if("failed".equals(status))return "ACCEPT_FAILED";
            else if("RESULT_COMMITTED".equals(state))return "pending".equals(status)?"ACCEPTING":"RESULT_READY";
            else if("FAILED".equals(state)||"DEAD".equals(bootstrap))return "FAILED";
            else if(List.of("CANCELLED","REVOKED","ABANDONED").contains(state==null?"":state))return "CANCELLED";
            else return state==null && conv==null?"QUEUED":waiting?"WAITING_PROVIDER":"RUNNING";
    }
}
