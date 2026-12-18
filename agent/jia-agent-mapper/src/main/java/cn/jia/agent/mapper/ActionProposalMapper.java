package cn.jia.agent.mapper;

import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import org.apache.ibatis.annotations.*;
import java.util.List;

/** Private command projection only. Never append a visible chat message or put a draft into model context. */
public interface ActionProposalMapper {
    record Card(String id,String message,String kind,String source,String target,String revision,long version,
                String state,String preview,String command,String result,long expires) {}
    String OWN=ToolScheduleMapper.OWN+" AND actor_id=#{actor} AND conversation_id=#{chat} AND generation=#{generation}";
    String SELECT="SELECT id,message_id,action_kind,source_sha256,target_ref,target_revision,version,state,preview_sha256,command_sha256,result_ref,expires_at FROM chat_action_proposal WHERE "+OWN;
    @Select(SELECT+" AND action_kind IN ('COMMISSION_CREATE','COMMISSION_RESCHEDULE') ORDER BY expires_at DESC,id DESC LIMIT 100")
    List<Card> cards(@Param("s") OwnerScope s,@Param("actor") String actor,@Param("chat") String chat,@Param("generation") long generation);
    @Select(SELECT+" AND message_id=#{message} AND action_kind=#{kind} FOR UPDATE")
    Card lock(@Param("s") OwnerScope s,@Param("actor") String actor,@Param("chat") String chat,@Param("generation") long generation,
              @Param("message") String message,@Param("kind") String kind);
    @Insert("""
        INSERT INTO chat_action_proposal (id,tenant_id,client_id,owner_jiacn,actor_id,conversation_id,generation,message_id,action_kind,
                source_sha256,target_ref,target_revision,version,state,expires_at)
        VALUES(#{v.id},#{s.tenantId},#{s.clientId},#{s.ownerJiacn},#{actor},#{chat},#{generation},#{v.message},#{v.kind},
                #{v.source},#{v.target},#{v.revision},1,'DRAFT',#{v.expires})
        """)
    void insert(@Param("s") OwnerScope s,@Param("actor") String actor,@Param("chat") String chat,@Param("generation") long generation,@Param("v") Card v);
    @Update("UPDATE chat_action_proposal SET version=version+1,state=#{state},preview_sha256=#{preview},command_sha256=#{command},result_ref=#{result} WHERE "
            +OWN+" AND id=#{v.id} AND version=#{v.version} AND state IN ('DRAFT','READY')")
    int move(@Param("s") OwnerScope s,@Param("actor") String actor,@Param("chat") String chat,@Param("generation") long generation,
             @Param("v") Card v,@Param("state") String state,@Param("preview") String preview,@Param("command") String command,@Param("result") String result);
    @Select("""
        SELECT content FROM chat_message WHERE id=#{message} AND BINARY conversation_id=BINARY #{chat}
          AND BINARY tenant_id=BINARY #{s.tenantId} AND BINARY client_id=BINARY #{s.clientId} AND BINARY jiacn=BINARY #{s.ownerJiacn}
          AND conversation_type='juyiting' AND sender_type='user' AND message_type='USER' FOR SHARE
        """)
    String message(@Param("s") OwnerScope s,@Param("chat") String chat,@Param("message") long message);
    record Message(String id, String proposal, Long createdAt) {}
    @Select("""
        SELECT CAST(u.id AS CHAR), JSON_EXTRACT(m.metadata,'$.conversationProposal'), t.created_at
        FROM (SELECT id FROM chat_message WHERE conversation_id=#{chat} AND BINARY conversation_id=BINARY #{chat}
          AND BINARY tenant_id=BINARY #{s.tenantId} AND BINARY client_id=BINARY #{s.clientId} AND BINARY jiacn=BINARY #{s.ownerJiacn}
          AND conversation_type='juyiting' AND sender_type='user' AND message_type='USER' ORDER BY id DESC LIMIT 1) u
        JOIN chat_turn t ON t.conversation_id=#{chat} AND BINARY t.conversation_id=BINARY #{chat}
          AND BINARY t.tenant_id=BINARY #{s.tenantId} AND BINARY t.client_id=BINARY #{s.clientId} AND BINARY t.owner_jiacn=BINARY #{s.ownerJiacn}
          AND t.conversation_generation=#{generation} AND BINARY t.target_agent_id=BINARY #{agent}
          AND t.route IN ('CHAT','EXECUTE') AND t.state IN ('FINAL_PERSISTED','PUBLISHED')
        JOIN chat_message m ON m.id=t.final_message_id AND m.message_type='ASSISTANT'
          AND BINARY m.conversation_id=BINARY t.conversation_id AND BINARY m.tenant_id=BINARY t.tenant_id
          AND BINARY m.client_id=BINARY t.client_id AND BINARY m.jiacn=BINARY t.owner_jiacn
          AND JSON_UNQUOTE(JSON_EXTRACT(m.metadata,'$.replyToMessageId'))=CAST(u.id AS CHAR)
        ORDER BY t.created_at DESC,m.id DESC LIMIT 1
        """)
    Message latest(@Param("s") OwnerScope s,@Param("chat") String chat,@Param("generation") long generation,@Param("agent") String agent);
    // An ordinary task charge is not an escrow-funded bounty. Only the latter is excluded.
    @Select("""
        SELECT t.reward_status FROM agent_task_meta t
        WHERE t.tenant_id=#{s.tenantId} AND t.client_id=#{s.clientId} AND t.owner_jiacn=#{s.ownerJiacn}
          AND t.task_id=#{task} AND t.collaboration_mode='single' AND t.max_agents=1
          AND NOT EXISTS (SELECT 1 FROM agent_task_funding f WHERE f.tenant_id=#{s.tenantId}
            AND f.client_id=#{s.clientId} AND f.task_id=#{task} FOR SHARE)
        FOR SHARE
        """)
    String task(@Param("s") OwnerScope s,@Param("task") String task);
}
