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
    public ChatPrivateInbox(JdbcTemplate jdbc,AgentService agents) {this.jdbc=jdbc;this.agents=agents;}

    @Transactional(propagation=Propagation.MANDATORY)
    public void append(Scope s,long conversation,long generation,String agent,String request,long message) {
        // A current read, not a pre-lock repeatable-read snapshot. Replay never allocates a second position.
        var last=jdbc.query("""
            SELECT reply_seq FROM chat_private_reply WHERE tenant_id=? AND owner_jiacn=? AND client_id=?
            AND conversation_id=? AND generation=? ORDER BY reply_seq DESC LIMIT 1 FOR UPDATE
            """,(r,n)->r.getLong(1),s.tenant,s.owner,s.client,conversation,generation);
        long next=last.isEmpty()?1:Math.incrementExact(last.getFirst());
        if(jdbc.update("""
            INSERT INTO chat_private_reply(tenant_id,owner_jiacn,client_id,conversation_id,generation,
                reply_seq,agent_id,request_id,message_id,committed_at) VALUES(?,?,?,?,?,?,?,?,?,?)
            """,s.tenant,s.owner,s.client,conversation,generation,next,agent,request,message,System.currentTimeMillis())!=1)
            throw new IllegalStateException("Private inbox insert failed");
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
            FROM chat_private_reply r JOIN chat_conversation c ON c.id=r.conversation_id
              AND c.lifecycle_generation=r.generation AND c.deleted_at IS NULL AND c.task_id IS NULL
              AND BINARY c.conversation_type='juyiting' AND BINARY c.conversation_scope_type='private'
              AND BINARY c.target_agent_id=BINARY r.agent_id AND BINARY c.conversation_scope_key=BINARY CONCAT('agent:',r.agent_id)
              AND CASE WHEN JSON_VALID(c.target_agent_ids) THEN JSON_LENGTH(c.target_agent_ids)=1 AND BINARY JSON_UNQUOTE(JSON_EXTRACT(c.target_agent_ids,'$[0]'))=BINARY r.agent_id ELSE FALSE END
              AND BINARY c.tenant_id=BINARY r.tenant_id AND BINARY c.jiacn=BINARY r.owner_jiacn AND BINARY c.client_id=BINARY r.client_id
            JOIN chat_message m ON m.id=r.message_id AND BINARY m.conversation_id=BINARY CAST(c.id AS CHAR)
              AND BINARY m.tenant_id=BINARY r.tenant_id AND BINARY m.jiacn=BINARY r.owner_jiacn AND BINARY m.client_id=BINARY r.client_id
              AND BINARY m.message_type='ASSISTANT' AND BINARY m.sender_type='agent' AND BINARY m.conversation_type='juyiting'
            WHERE r.tenant_id=? AND r.owner_jiacn=? AND r.client_id=?
            """;
    @Transactional(readOnly=true)
    public Snapshot snapshot(Scope s) {
        var ids=allowed();
        var pins=jdbc.query("SELECT agent_id,pinned,revision FROM chat_private_pin WHERE tenant_id=? AND owner_jiacn=? AND client_id=?",
                (r,n)->new Pin(r.getString(1),r.getBoolean(2),r.getString(3)),s.tenant,s.owner,s.client);
        var threads=jdbc.query("""
            SELECT agent_id,conversation_id,generation,title,reply_seq,message_id,unread,committed_at FROM (
              SELECT r.agent_id,r.conversation_id,r.generation,c.title,r.reply_seq,r.message_id,r.committed_at,
                COUNT(*) OVER (PARTITION BY r.conversation_id,r.generation) AS unread,
                ROW_NUMBER() OVER (PARTITION BY r.conversation_id,r.generation ORDER BY r.reply_seq DESC) AS ordinal_no
            """+VISIBLE+" AND r.seen=FALSE) t WHERE ordinal_no=1 ORDER BY committed_at DESC,conversation_id DESC",
                (r,n)->new Unread(r.getString(1),r.getString(2),r.getString(3),Objects.requireNonNullElse(r.getString(4),"密议"),
                        r.getString(5),r.getString(6),r.getString(7),r.getLong(8)),s.tenant,s.owner,s.client);
        return new Snapshot(pins.stream().filter(p->ids.contains(p.agentId)).toList(),threads.stream().filter(t->ids.contains(t.agentId)).toList());
    }

    @Transactional
    public Read read(Scope s,long conversation,long generation,long through) {
        var ids=allowed();
        var live=jdbc.query("SELECT target_agent_id FROM chat_conversation WHERE id=? AND lifecycle_generation=? AND deleted_at IS NULL " +
                "AND BINARY tenant_id=BINARY ? AND BINARY jiacn=BINARY ? AND BINARY client_id=BINARY ? FOR UPDATE",
                (r,n)->r.getString(1),conversation,generation,s.tenant,s.owner,s.client);
        if(live.size()!=1 || !ids.contains(live.getFirst()))throw new Unavailable();
        var match=jdbc.query("SELECT r.agent_id "+VISIBLE+" AND r.conversation_id=? AND r.generation=? AND r.reply_seq=? FOR UPDATE",
                (r,n)->r.getString(1),s.tenant,s.owner,s.client,conversation,generation,through);
        if(!match.equals(live))throw new Unavailable();
        jdbc.update("""
            UPDATE chat_private_reply SET seen=TRUE WHERE tenant_id=? AND owner_jiacn=? AND client_id=?
            AND conversation_id=? AND generation=? AND reply_seq<=? AND seen=FALSE
            """,s.tenant,s.owner,s.client,conversation,generation,through);
        // Current locking read also sees confirmations committed while this transaction waited for the root.
        var rows=jdbc.query("SELECT r.reply_seq,r.seen "+VISIBLE+" AND r.conversation_id=? AND r.generation=? AND r.reply_seq>=? FOR UPDATE",
                (r,n)->r.getBoolean(2)?r.getLong(1):0L,s.tenant,s.owner,s.client,conversation,generation,through);
        if(rows.isEmpty())throw new Unavailable();
        return new Read(Long.toString(conversation),Long.toString(generation),Long.toString(Collections.max(rows)),
                Long.toString(rows.stream().filter(v->v==0L).count()));
    }

    @Transactional
    public Pin pin(Scope s,String agent,boolean pinned,long expected) {
        if(!allowed().contains(agent))throw new Unavailable();
        jdbc.update("""
            INSERT INTO chat_private_pin(tenant_id,owner_jiacn,client_id,agent_id,pinned,revision) VALUES(?,?,?,?,FALSE,0)
            ON DUPLICATE KEY UPDATE revision=revision
            """,s.tenant,s.owner,s.client,agent);
        Pin prior=jdbc.queryForObject("SELECT pinned,revision FROM chat_private_pin WHERE tenant_id=? AND owner_jiacn=? AND client_id=? AND agent_id=? FOR UPDATE",
                (r,n)->new Pin(agent,r.getBoolean(1),r.getString(2)),s.tenant,s.owner,s.client,agent);
        if(prior.pinned==pinned)return prior;
        if(!prior.revision.equals(Long.toString(expected)))throw new Conflict();
        if(jdbc.update("UPDATE chat_private_pin SET pinned=?,revision=revision+1 WHERE tenant_id=? AND owner_jiacn=? AND client_id=? AND agent_id=? AND revision=?",
                pinned,s.tenant,s.owner,s.client,agent,expected)!=1)throw new Conflict();
        return new Pin(agent,pinned,Long.toString(Math.incrementExact(expected)));
    }
}
