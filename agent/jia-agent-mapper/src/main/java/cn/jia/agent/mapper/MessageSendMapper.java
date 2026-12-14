package cn.jia.agent.mapper;

import cn.jia.agent.service.SkillCapabilityLookup.Scope;
import org.apache.ibatis.annotations.*;

public interface MessageSendMapper {
    record Grant(String id,String account,long expiresAt) {
        @Override public String toString(){return "Grant[redacted]";}
    }
    record Receipt(String requestSha,String outcome) {}
    @Select("""
        SELECT id,account,expires_at FROM agent_message_grant
        WHERE EXISTS (SELECT 1
        """ + AgentExternalServicePolicyMapper.BOUND_IDENTITIES + """
            WHERE BINARY i.tenant_id=BINARY #{s.tenantId} AND BINARY i.client_id=BINARY #{s.clientId}
              AND BINARY i.owner_jiacn=BINARY #{s.ownerJiacn} AND BINARY i.canonical_agent_id=BINARY #{s.agentId}
              AND i.lifecycle_status='ACTIVE' AND i.canonical_type!='SYSTEM')
          AND tenant_id=#{s.tenantId} AND client_id=#{s.clientId} AND owner_jiacn=#{s.ownerJiacn} AND agent_id=#{s.agentId}
          AND installation_id=#{installation} AND package_sha=#{sha} AND channel=#{channel}
          AND verified_at>0 AND verified_at<=#{now} AND revoked_at IS NULL AND expires_at>#{now}
          AND ((#{scheduled}=1 AND allow_schedule=1 AND account=#{recipient})
            OR (#{scheduled}=0 AND allow_execution=1 AND recipient=#{recipient})) FOR UPDATE
        """)
    Grant grant(@Param("s") Scope scope,@Param("installation") String installation,@Param("sha") String sha,
                @Param("channel") String channel,@Param("recipient") String recipient,@Param("scheduled") boolean scheduled,@Param("now") long now);
    @Update("UPDATE agent_message_grant SET next_allowed_at=#{now}+min_interval_ms WHERE id=#{id} AND min_interval_ms>0 AND next_allowed_at<=#{now} AND revoked_at IS NULL AND expires_at>#{now}")
    int consume(@Param("id") String id,@Param("now") long now);
    @Select("SELECT request_sha,CASE WHEN outcome IN ('SENDING','QUEUED') AND (deadline IS NULL OR deadline<=UNIX_TIMESTAMP(NOW(3))*1000) THEN IF(outcome='SENDING','UNKNOWN','EXPIRED') ELSE outcome END AS outcome FROM agent_message_receipt WHERE operation_sha=#{op}")
    Receipt receipt(@Param("op") String operation);
    record Pending(String operation,String channel,String account,String title,String content,long deadline,String deliverySha) {
        @Override public String toString(){return "Pending[redacted]";}
    }
    @Insert("""
        INSERT INTO agent_message_receipt(operation_sha,request_sha,grant_id,outcome,started_at,scheduled,
          delivery_sha,delivery_title,delivery_content,deadline)
        VALUES(#{op},#{digest},#{grant},'QUEUED',#{now},#{scheduled},#{delivery},#{title},#{content},#{deadline})
        """)
    int begin(@Param("op") String operation,@Param("digest") String digest,@Param("grant") String grant,
              @Param("now") long now,@Param("scheduled") boolean scheduled,@Param("delivery") String delivery,
              @Param("title") String title,@Param("content") String content,@Param("deadline") long deadline);
    @Select("""
        SELECT r.operation_sha AS operation,g.channel,g.account,r.delivery_title AS title,r.delivery_content AS content,LEAST(r.deadline,g.expires_at) AS deadline,r.delivery_sha
        FROM agent_message_grant g JOIN agent_message_receipt r ON r.grant_id=g.id
        WHERE g.tenant_id=#{s.tenantId} AND g.client_id=#{s.clientId} AND g.owner_jiacn=#{s.ownerJiacn} AND g.agent_id=#{s.agentId}
          AND g.installation_id=#{id} AND g.package_sha=#{sha} AND g.revoked_at IS NULL
          AND g.verified_at>0 AND g.verified_at<=r.started_at AND g.expires_at>#{now}
          AND r.outcome='QUEUED' AND r.deadline>#{now} AND r.claim_sha IS NULL
          AND ((#{op} IS NULL AND g.allow_schedule=1 AND r.scheduled=1) OR
               (r.operation_sha=#{op} AND g.allow_execution=1 AND r.scheduled=0))
        ORDER BY r.started_at,r.operation_sha LIMIT 1 FOR UPDATE
        """)
    Pending next(@Param("s") Scope scope,@Param("id") String installation,@Param("sha") String sha,
                 @Param("op") String operation,@Param("now") long now);
    @Update("""
        UPDATE agent_message_receipt SET outcome='SENDING',claim_sha=#{claim},delivery_title=NULL,delivery_content=NULL
        WHERE operation_sha=#{op} AND outcome='QUEUED' AND claim_sha IS NULL AND deadline>#{now}
        """)
    int take(@Param("op") String operation,@Param("claim") String claim,@Param("now") long now);
    @Update("""
        UPDATE agent_message_receipt SET outcome=#{result},finished_at=#{now},claim_sha=NULL
        WHERE operation_sha=#{op} AND claim_sha=#{claim} AND outcome='SENDING' AND deadline>#{now}
        """)
    int finish(@Param("op") String operation,@Param("claim") String claim,@Param("result") String result,@Param("now") long now);
    @Update("""
        UPDATE agent_message_receipt SET outcome=IF(outcome='QUEUED','EXPIRED','UNKNOWN'),finished_at=#{now},
          claim_sha=NULL,delivery_title=NULL,delivery_content=NULL
        WHERE outcome IN ('QUEUED','SENDING') AND deadline<=#{now} LIMIT 200
        """)
    int expire(@Param("now") long now);
}
