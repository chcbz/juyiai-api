package cn.jia.chat.service;

import cn.jia.agent.service.AgentService;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

/** Only newly committed PRIVATE native results. The projector holds the conversation root lock. */
@Service
@ConditionalOnProperty(name="chat.private-inbox.enabled", havingValue="true")
public class ChatPrivateInbox {
    public record Scope(String tenant,String owner,String client) {}
    public record Pin(String agentId,boolean pinned,String revision) {}
    public record Unread(String agentId,String conversationId,String generation,String title,
                         String throughSequence,String messageId,String unreadCount,long lastActivityAt) {}
    public record Snapshot(List<Pin> pins,List<Unread> threads) {}
    public record Read(String conversationId,String generation,String readSequence,String unreadCount) {}
    public static class Unavailable extends RuntimeException {}
    public static class Conflict extends RuntimeException {}
    private final JdbcTemplate jdbc;
    private final AgentService agents;
    private final UserStreamState state;
    private static final String KIND="CHAT_PRIVATE";
    private static UserStreamState.Reader reader(Scope s){return new UserStreamState.Reader(s.tenant,s.owner,s.client);}
    private static UserStreamState.Stream stream(Scope s,long id,long generation){
        return new UserStreamState.Stream(reader(s),KIND,Long.toString(id),generation);
    }
    private static UserStreamState.TargetSet targets(Scope s){return new UserStreamState.TargetSet(reader(s),KIND,"AGENT");}
    private static Pin toPin(UserStreamState.Pin p){return new Pin(p.id(),p.pinned(),Long.toString(p.revision()));}
    public ChatPrivateInbox(JdbcTemplate jdbc,AgentService agents) {this.jdbc=jdbc;this.agents=agents;this.state=new UserStreamState(jdbc);}

    @Transactional(propagation=Propagation.MANDATORY)
    public void append(Scope s,long conversation,long generation,String agent,String request,long message) {
        state.append(stream(s,conversation,generation),"AGENT",agent,request,Long.toString(message));
    }

    private Set<String> allowed() {
        var page=agents.listRoster(null,null,1,100);
        if(page==null || page.getList()==null || page.getTotal()!=page.getList().size())throw new Unavailable();
        Set<String> ids=new HashSet<>();
        for(var a:page.getList())if(Boolean.TRUE.equals(a.getBoundToMe()) && Boolean.TRUE.equals(a.getCanOperate())
                && !Boolean.TRUE.equals(a.getSystemAgent()) && a.getAgentId()!=null)ids.add(a.getAgentId());
        return ids;
    }
    private static final String VISIBLE="""
            FROM user_stream_receipt r JOIN chat_conversation c ON c.id=CAST(r.stream_id AS UNSIGNED) AND BINARY CAST(c.id AS CHAR)=BINARY r.stream_id
              AND c.lifecycle_generation=r.generation AND c.deleted_at IS NULL AND c.task_id IS NULL
              AND BINARY c.conversation_type='juyiting' AND BINARY c.conversation_scope_type='private'
              AND BINARY c.target_agent_id=BINARY r.producer_id AND BINARY c.conversation_scope_key=BINARY CONCAT('agent:',r.producer_id)
              AND CASE WHEN JSON_VALID(c.target_agent_ids) THEN JSON_LENGTH(c.target_agent_ids)=1 AND BINARY JSON_UNQUOTE(JSON_EXTRACT(c.target_agent_ids,'$[0]'))=BINARY r.producer_id ELSE FALSE END
              AND BINARY c.tenant_id=BINARY r.tenant_id AND BINARY c.jiacn=BINARY r.owner_jiacn AND BINARY c.client_id=BINARY r.client_id
            JOIN chat_message m ON m.id=CAST(r.item_id AS UNSIGNED) AND BINARY CAST(m.id AS CHAR)=BINARY r.item_id AND BINARY m.conversation_id=BINARY CAST(c.id AS CHAR)
              AND BINARY m.tenant_id=BINARY r.tenant_id AND BINARY m.jiacn=BINARY r.owner_jiacn AND BINARY m.client_id=BINARY r.client_id
              AND BINARY m.message_type='ASSISTANT' AND BINARY m.sender_type='agent' AND BINARY m.conversation_type='juyiting'
            WHERE r.tenant_id=? AND r.owner_jiacn=? AND r.client_id=? AND r.stream_kind=? AND r.producer_kind='AGENT'
            """;
    @Transactional(readOnly=true)
    public Snapshot snapshot(Scope s) {
        var ids=allowed();
        var pins=state.pins(targets(s)).stream().map(ChatPrivateInbox::toPin).toList();
        var threads=jdbc.query("""
            SELECT producer_id,stream_id,generation,title,position_no,item_id,unread,committed_at FROM (
              SELECT r.producer_id,r.stream_id,r.generation,c.title,r.position_no,r.item_id,r.committed_at,
                COUNT(*) OVER (PARTITION BY r.stream_id,r.generation) AS unread,
                ROW_NUMBER() OVER (PARTITION BY r.stream_id,r.generation ORDER BY r.position_no DESC) AS ordinal_no
            """+VISIBLE+" AND r.seen=FALSE) t WHERE ordinal_no=1 ORDER BY committed_at DESC,stream_id DESC",
                (r,n)->new Unread(r.getString(1),r.getString(2),r.getString(3),Objects.requireNonNullElse(r.getString(4),"密议"),
                        r.getString(5),r.getString(6),r.getString(7),r.getLong(8)),s.tenant,s.owner,s.client,KIND);
        return new Snapshot(pins.stream().filter(p->ids.contains(p.agentId)).toList(),threads.stream().filter(t->ids.contains(t.agentId)).toList());
    }

    @Transactional
    public Read read(Scope s,long conversation,long generation,long through) {
        var ids=allowed();
        var live=jdbc.query("SELECT target_agent_id FROM chat_conversation WHERE id=? AND lifecycle_generation=? AND deleted_at IS NULL " +
                "AND BINARY tenant_id=BINARY ? AND BINARY jiacn=BINARY ? AND BINARY client_id=BINARY ? FOR UPDATE",
                (r,n)->r.getString(1),conversation,generation,s.tenant,s.owner,s.client);
        if(live.size()!=1 || !ids.contains(live.getFirst()))throw new Unavailable();
        var match=jdbc.query("SELECT r.producer_id "+VISIBLE+" AND r.stream_id=? AND r.generation=? AND r.position_no=? FOR UPDATE",
                (r,n)->r.getString(1),s.tenant,s.owner,s.client,KIND,Long.toString(conversation),generation,through);
        if(!match.equals(live))throw new Unavailable();
        state.acknowledge(stream(s,conversation,generation),through);
        // Current locking read also sees confirmations committed while this transaction waited for the root.
        var rows=jdbc.query("SELECT r.position_no,r.seen "+VISIBLE+" AND r.stream_id=? AND r.generation=? AND r.position_no>=? FOR UPDATE",
                (r,n)->r.getBoolean(2)?r.getLong(1):0L,s.tenant,s.owner,s.client,KIND,Long.toString(conversation),generation,through);
        if(rows.isEmpty())throw new Unavailable();
        return new Read(Long.toString(conversation),Long.toString(generation),Long.toString(Collections.max(rows)),
                Long.toString(rows.stream().filter(v->v==0L).count()));
    }

    @Transactional
    public Pin pin(Scope s,String agent,boolean pinned,long expected) {
        if(!allowed().contains(agent))throw new Unavailable();
        try{return toPin(state.pin(targets(s),agent,pinned,expected));}
        catch(UserStreamState.Conflict stale){throw new Conflict();}
    }
}
