package cn.jia.chat.service;

import cn.jia.agent.service.impl.team.core.TeamFailure;
import cn.jia.agent.team.*;
import cn.jia.agent.team.TeamAccess.*;
import cn.jia.agent.team.TeamState.Current;
import cn.jia.chat.service.TeamChatStore.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;

/** Team owner actions. TeamAccess owns the root transaction; chat never dispatches these messages. */
@Service
public class TeamChatService implements TeamPorts.Chat, TeamReview.Thread {
    private static final String REVISION="TEAM_REVISION_V1", DELIVERY="TEAM_DELIVERY_V1", ANSWER="TEAM_ANSWER_V1";
    private static final String SUMMARY="团队已提交正式成果，请查看本批次后验收或提出修改。";
    private final TeamChatStore store;
    private final ObjectProvider<TeamAccess> access;
    @Value("${chat.delivery-review.enabled:false}") private boolean reviewEnabled=true;

    public TeamChatService(JdbcTemplate jdbc,ObjectProvider<TeamAccess> access) {
        this.store=new TeamChatStore(jdbc);
        this.access=access;
    }
    private TeamAccess authority() {
        var value=access.getIfUnique();
        if (value==null) throw unavailable();
        return value;
    }
    /** Persistent marker, not collaboration mode: legacy teams still use their original paths. */
    public boolean marked(String tenant,String client,String owner,String task) {
        return task!=null && !task.isBlank() && authority().marked(new TeamScope(tenant,client,owner,task));
    }
    @Override public boolean ready(TeamScope scope) {
        return reviewEnabled && scope.taskId().codePointCount(0,scope.taskId().length())<=64 && access.getIfUnique()!=null;
    }
    @Override public String bind(TeamScope s,String planId,long generation,String grantId,TeamState.Executor lead) {
        TeamChatStore.transaction();
        return authority().locked(s,(root,c)->{
            var r=c.run(); var frozen=c.frozen();
            if (!planId.equals(r.planId()) || generation!=r.generation() || !grantId.equals(r.grantId())
                    || !"HELD".equals(r.holdState()) || !frozen.target(frozen.plan().lead().slot()).executor().equals(lead)
                    || !s.tenantId().equals(lead.tenantId()) || !s.clientId().equals(lead.clientId())) throw stale();
            return store.bind(c);
        });
    }
    private static Map<String,Object> metadata(Current c,String action) {
        var m=new LinkedHashMap<String,Object>();
        m.put("action",action); m.put("taskId",c.scope().taskId()); m.put("planId",c.run().planId());
        m.put("generation",Long.toString(c.run().generation()));
        m.put("assignmentRevision",Long.toString(c.run().assignmentRevision()));
        m.put("agentId",c.frozen().plan().lead().agentId());
        return m;
    }
    @Override public String answer(Current c,String questionId,String basisDigest,Map<String,String> choices) {
        var s=c.scope(); var ref=store.thread(c);
        var q=authority().pending(s,c.run().generation()).orElseThrow(()->new TeamFailure("DECISION_STALE"));
        if (!c.run().initialized() || !q.questionId().equals(questionId) || !q.basisDigest().equals(basisDigest))
            throw new TeamFailure("DECISION_STALE");
        require(choices.size()==q.fields().size() && q.fields().stream().allMatch(f->
                f.options().stream().anyMatch(o->o.optionId().equals(choices.get(f.fieldId())))));
        String key=digest(List.of(c.run().generation(),questionId));
        String hash=digest(List.of(basisDigest,choices));
        var old=store.find(s,ref,ANSWER,key,true);
        if (old!=null) {
            if (!hash.equals(old.requestHash())) throw new TeamFailure("DECISION_STALE");
            return Long.toString(old.message());
        }
        var meta=metadata(c,ANSWER);
        meta.put("questionId",questionId); meta.put("basisDigest",basisDigest);
        // The selected option IDs live in CORE's decision, not in the lead's message history.
        meta.put("choiceDigest",hash);
        var message=new Message(true,"已确认本轮问题的处理方式。",canonical(meta));
        long id=store.append(s,ref,message);
        store.link(s,ref,ANSWER,key,id,message,hash,"{}");
        return Long.toString(id);
    }
    private static boolean validSources(Current c,Delivery d,Map<String,String> artifacts) {
        var sink=c.frozen().plan().nodes().stream().filter(n->"FINAL".equals(n.kind())).findFirst().orElseThrow();
        return c.run().initialized() && d!=null && TeamPlan.id(d.deliveryId()) && artifacts!=null && !artifacts.isEmpty()
                && artifacts.keySet().equals(Set.copyOf(sink.outputs())) && artifacts.values().stream().allMatch(TeamPlan::id)
                && new HashSet<>(artifacts.values()).size()==artifacts.size();
    }
    private static String source(Current c,Delivery d,Map<String,String> artifacts) {
        var meta=metadata(c,DELIVERY);
        meta.put("deliveryRef",d); meta.put("artifactIdsByPort",artifacts);
        meta.put("allocationRevision",Long.toString(c.run().allocationRevision()));
        meta.put("allocationDigest",c.run().allocationDigest());
        return canonical(meta);
    }
    @Override public void submitted(Current c,Delivery d,Map<String,String> artifacts) {
        if (!validSources(c,d,artifacts)) throw stale();
        var ref=store.thread(c); var s=c.scope(); String meta=source(c,d,artifacts);
        var old=store.find(s,ref,DELIVERY,d.deliveryId(),false);
        if (old!=null) {
            if (!meta.equals(old.metadata()) || !digest(meta).equals(old.requestHash())) throw stale();
            return;
        }
        var message=new Message(false,SUMMARY,meta);
        long id=store.append(s,ref,message);
        store.link(s,ref,DELIVERY,d.deliveryId(),id,message,digest(meta),"{}");
    }
    @Override public boolean complete(Current c,Delivery d,Map<String,String> artifacts) {
        if (!validSources(c,d,artifacts)) return false;
        try {
            var row=store.find(c.scope(),store.thread(c),DELIVERY,d.deliveryId(),false);
            return row!=null && source(c,d,artifacts).equals(row.metadata()) && digest(row.metadata()).equals(row.requestHash());
        } catch (TeamFailure damaged) {
            if (damaged.status()==503) throw damaged;
            return false;
        }
    }
    public TeamScope resolve(String tenant,String client,String owner,String conversation) {
        require(conversation!=null && conversation.matches("[1-9][0-9]{0,18}"));
        try { return new TeamScope(tenant,client,owner,store.task(tenant,client,owner,conversation)); }
        catch (IllegalArgumentException malformed) { throw missing(); }
    }
    static void validate(Revision action) {
        require(action!=null && TeamPlan.id(action.planId()) && action.generation()>0 && action.controlVersion()>0);
        var d=action.deliveryRef(); var ids=action.targetNodeIds(); String text=action.instruction();
        require(d!=null && TeamPlan.id(d.deliveryId()) && d.deliveryVersion()!=null && d.deliveryVersion().matches("[1-9][0-9]{0,18}")
                && d.batchSha256()!=null && d.batchSha256().matches("[0-9a-f]{64}") && !ids.isEmpty() && ids.size()<=24
                && ids.stream().allMatch(n->n.matches("[a-z][a-z0-9_-]{0,39}")) && new HashSet<>(ids).size()==ids.size()
                && text!=null && !text.isBlank() && text.codePointCount(0,text.length())<=500
                && text.codePoints().noneMatch(cp->cp==0 || cp>=0xd800 && cp<=0xdfff));
        try { Long.parseLong(d.deliveryVersion()); } catch (NumberFormatException overflow) { throw invalid(); }
    }
    public Map<String,Object> receipt(TeamScope s,String payer,String conversation,String key) {
        return revision(s,payer,conversation,key,null);
    }
    public Map<String,Object> revise(TeamScope s,String payer,String conversation,String key,Revision action) {
        validate(action);
        return revision(s,payer,conversation,key,action);
    }
    private Map<String,Object> revision(TeamScope s,String payer,String conversation,String key,Revision action) {
        require(key!=null && key.matches("[!-~]{16,100}"));
        return authority().locked(s,(root,c)->{
            if (!c.frozen().payerUserId().equals(payer)) throw missing();
            var ref=store.thread(c);
            if (!ref.key().equals(conversation)) throw missing();
            var old=store.find(s,ref,REVISION,key,true);
            if (old!=null) {
                if (action!=null && !digest(List.of(conversation,payer,action)).equals(old.requestHash())) throw new TeamFailure("KEY_REUSED");
                var receipt=object(old.receipt());
                if (!receipt.keySet().equals(Set.of("schema","taskId","serverTimeMs","state","operationId","planId","generation","controlVersion"))
                        || !s.taskId().equals(receipt.get("taskId")) || !"team-2".equals(receipt.get("schema"))
                        || !"COMMITTED".equals(receipt.get("state"))) throw unavailable();
                return receipt;
            }
            if (action==null) throw missing();
            var d=action.deliveryRef();
            if (!c.run().initialized() || c.run().generation()!=action.generation() || c.run().controlVersion()!=action.controlVersion()
                    || !c.run().planId().equals(action.planId()) || !"reviewing".equals(root.getRewardStatus())
                    || authority().delivery(s,c.run().generation()).filter(d::equals).isEmpty()) throw stale();
            require(c.refs().stream().map(TeamState.NodeRef::nodeId).toList().containsAll(action.targetNodeIds()));
            var original=store.find(s,ref,DELIVERY,d.deliveryId(),false);
            if (original==null || !digest(original.metadata()).equals(original.requestHash())) throw stale();
            var artifacts=read(original.metadata(),DeliveryMetadata.class).artifactIdsByPort();
            if (!validSources(c,d,artifacts) || !source(c,d,artifacts).equals(original.metadata())) throw stale();
            var meta=metadata(c,REVISION);
            meta.put("deliveryRef",d); meta.put("targetNodeIds",action.targetNodeIds());
            meta.put("controlVersion",Long.toString(action.controlVersion()));
            var message=new Message(true,action.instruction(),canonical(meta));
            long id=store.append(s,ref,message);
            // Original user message key, not the request correlation or a retry-generated ID.
            var result=authority().revise(s,payer,conversation,key,action);
            if (result==null || !TeamPlan.id(result.operationId()) || !action.planId().equals(result.planId())
                    || result.generation()!=Math.incrementExact(action.generation()) || result.controlVersion()<=action.controlVersion()) throw unavailable();
            Map<String,Object> response=Map.of("schema","team-2","taskId",s.taskId(),"serverTimeMs",Long.toString(System.currentTimeMillis()),
                    "operationId",result.operationId(),"state","COMMITTED","planId",result.planId(),
                    "generation",Long.toString(result.generation()),"controlVersion",Long.toString(result.controlVersion()));
            store.link(s,ref,REVISION,key,id,message,digest(List.of(conversation,payer,action)),canonical(response));
            return response;
        });
    }
    record DeliveryMetadata(String action,String taskId,String planId,String generation,String assignmentRevision,
                            String agentId,Delivery deliveryRef,Map<String,String> artifactIdsByPort,
                            String allocationRevision,String allocationDigest) { }
}
