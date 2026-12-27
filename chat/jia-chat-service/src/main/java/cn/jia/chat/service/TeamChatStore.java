package cn.jia.chat.service;

import cn.jia.agent.team.TeamScope;
import cn.jia.agent.team.TeamState.Current;
import cn.jia.chat.deliberation.ChatBountyBindingStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.sql.Statement;
import java.util.*;
import static cn.jia.agent.service.impl.team.core.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamJson.*;

/** Local SQL only, after S root. No generic sender, outbox, agent conversation or memory fan-out. */
final class TeamChatStore {
    record ThreadRef(long id, long lifecycle) { String key() { return Long.toString(id); } }
    record Anchor(long message, String requestHash, String metadata, String receipt) { }
    private final JdbcTemplate jdbc;
    private final ChatBountyBindingStore bindings;
    TeamChatStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        bindings = new ChatBountyBindingStore(jdbc);
    }
    private static ChatBountyBindingStore.Scope owner(TeamScope s) {
        return new ChatBountyBindingStore.Scope(s.tenantId(),s.ownerJiacn(),s.clientId());
    }
    static void transaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
    }
    String task(String tenant, String client, String owner, String conversation) {
        var tasks = jdbc.queryForList("""
                SELECT task_id FROM chat_bounty_binding WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND conversation_id=?
                """,String.class,tenant,client,owner,Long.parseLong(conversation));
        if (tasks.size()!=1) throw missing();
        return tasks.getFirst();
    }
    String bind(Current c) {
        transaction();
        TeamScope s=c.scope(); var scope=owner(s); long now=System.currentTimeMillis();
        String lead=c.frozen().plan().lead().agentId(), targets=canonical(List.of(lead));
        long revision=c.run().assignmentRevision();
        bindings.reserve(scope,s.taskId(),revision,now);
        var binding=bindings.lock(scope,s.taskId());
        if (binding.assignmentRevision()>revision) throw stale();
        var existing=bindings.findExistingBountyConversationIds(scope,s.taskId());
        if (existing.size()>1 || binding.conversationId()!=null && !existing.equals(List.of(binding.conversationId()))) throw stale();
        long id=existing.isEmpty()?insert("""
                INSERT INTO chat_conversation(tenant_id,client_id,jiacn,task_id,conversation_type,conversation_scope_type,
                  conversation_scope_key,title,target_agent_id,target_agent_ids,status,lifecycle_generation,create_time,update_time)
                VALUES(?,?,?,?,'juyiting','bounty',?,'团队议事',?,?,0,1,?,?)
                """,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),"task:"+s.taskId(),lead,targets,now,now):existing.getFirst();
        if (binding.conversationId()==null) {
            if (bindings.attach(scope,s.taskId(),revision,id,now)!=1) throw stale();
        } else if (binding.assignmentRevision()<revision && bindings.advance(scope,s.taskId(),binding.assignmentRevision(),revision,now)!=1) {
            throw stale();
        }
        // Do not forward a prior lead's context, or rewrite any historical message.
        if (!existing.isEmpty()) jdbc.update("""
                UPDATE chat_conversation SET target_agent_id=?,target_agent_ids=?,update_time=? WHERE id=?
                  AND BINARY tenant_id=BINARY ? AND BINARY client_id=BINARY ? AND BINARY jiacn=BINARY ? AND BINARY task_id=BINARY ?
                """,lead,targets,now,id,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId());
        return thread(c).key();
    }
    ThreadRef thread(Current c) {
        transaction();
        var s=c.scope(); var lead=c.frozen().plan().lead().agentId();
        ChatBountyBindingStore.Binding binding;
        try { binding=bindings.lock(owner(s),s.taskId()); }
        catch (IllegalStateException absent) { throw missing(); }
        if (binding.conversationId()==null || binding.assignmentRevision()!=c.run().assignmentRevision()) throw stale();
        var rows=jdbc.query("""
                SELECT id,lifecycle_generation FROM chat_conversation WHERE id=? AND deleted_at IS NULL AND status=0
                  AND BINARY tenant_id=BINARY ? AND BINARY client_id=BINARY ? AND BINARY jiacn=BINARY ? AND BINARY task_id=BINARY ?
                  AND BINARY conversation_type=BINARY 'juyiting' AND BINARY conversation_scope_type=BINARY 'bounty'
                  AND BINARY conversation_scope_key=BINARY ? AND lifecycle_generation>0
                  AND BINARY target_agent_id=BINARY ? AND BINARY target_agent_ids=BINARY ? FOR UPDATE
                """,(r,i)->new ThreadRef(r.getLong(1),r.getLong(2)),binding.conversationId(),s.tenantId(),s.clientId(),
                s.ownerJiacn(),s.taskId(),"task:"+s.taskId(),lead,canonical(List.of(lead)));
        if (rows.size()!=1) throw missing();
        return rows.getFirst();
    }
    private long insert(String sql,Object... args) {
        var keys=new GeneratedKeyHolder();
        if (jdbc.update(connection->{
            var stmt=connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i=0;i<args.length;i++) stmt.setObject(i+1,args[i]);
            return stmt;
        },keys)!=1 || keys.getKey()==null || keys.getKey().longValue()<=0) throw unavailable();
        return keys.getKey().longValue();
    }
    record Message(boolean user,String text,String metadata) {
        String type() { return user?"USER":"ASSISTANT"; }
        String sender() { return user?"user":"agent"; }
        String hash(ThreadRef ref,long id,String request,String receipt) {
            return digest(List.of(ref.id(),ref.lifecycle(),id,type(),sender(),text,metadata,request,receipt));
        }
        @Override public String toString() { return "Message[private]"; }
    }
    long append(TeamScope s,ThreadRef ref,Message m) {
        long now=System.currentTimeMillis();
        long id=insert("""
                INSERT INTO chat_message(tenant_id,client_id,jiacn,conversation_id,message_type,sender_type,sender_name,
                    conversation_type,sync_status,content,metadata,create_time,update_time)
                VALUES(?,?,?,?,?,?,?,'juyiting','EXCLUDED',?,?,?,?)
                """,s.tenantId(),s.clientId(),s.ownerJiacn(),ref.key(),m.type(),m.sender(),m.user()?"用户":"团队主责",m.text(),m.metadata(),now,now);
        jdbc.update("UPDATE chat_conversation SET update_time=? WHERE id=?",now,ref.id());
        return id;
    }
    void link(TeamScope s,ThreadRef ref,String action,String key,long id,Message m,String hash,String receipt) {
        if (jdbc.update("""
                INSERT INTO chat_team_message(tenant_id,client_id,owner_jiacn,task_id,action_name,action_key,conversation_id,
                    lifecycle_generation,message_id,request_hash,message_hash,receipt_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),action,key,ref.id(),ref.lifecycle(),id,hash,m.hash(ref,id,hash,receipt),receipt)!=1) throw unavailable();
    }
    Anchor find(TeamScope s,ThreadRef ref,String action,String key,boolean user) {
        var rows=jdbc.query("""
                SELECT a.message_id,a.request_hash,a.message_hash,a.receipt_json,m.message_type,m.sender_type,m.content,m.metadata,
                       a.conversation_id,a.lifecycle_generation
                  FROM chat_team_message a LEFT JOIN chat_message m ON m.id=a.message_id
                    AND BINARY m.tenant_id=BINARY a.tenant_id AND BINARY m.client_id=BINARY a.client_id AND BINARY m.jiacn=BINARY a.owner_jiacn
                    AND BINARY m.conversation_id=BINARY ? AND BINARY m.conversation_type=BINARY 'juyiting'
                 WHERE a.tenant_id=? AND a.client_id=? AND a.owner_jiacn=? AND a.task_id=? AND a.action_name=? AND a.action_key=? FOR UPDATE
                """,(r,i)->{
            var m=new Message(user,r.getString(7),r.getString(8)); long id=r.getLong(1);
            if (ref.id()!=r.getLong(9) || ref.lifecycle()!=r.getLong(10) || !m.type().equals(r.getString(5))
                    || !m.sender().equals(r.getString(6)) || m.text()==null || m.metadata()==null || !m.hash(ref,id,r.getString(2),r.getString(4)).equals(r.getString(3))) throw stale();
            return new Anchor(id,r.getString(2),m.metadata(),r.getString(4));
        },ref.key(),s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),action,key);
        return rows.isEmpty()?null:rows.getFirst();
    }
}
