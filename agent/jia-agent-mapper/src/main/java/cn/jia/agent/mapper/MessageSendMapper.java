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
    @Select("SELECT request_sha,outcome FROM agent_message_receipt WHERE operation_sha=#{op}")
    Receipt receipt(@Param("op") String operation);
    @Insert("INSERT INTO agent_message_receipt(operation_sha,request_sha,grant_id,outcome,started_at) VALUES(#{op},#{digest},#{grant},'SENDING',#{now})")
    int begin(@Param("op") String operation,@Param("digest") String digest,@Param("grant") String grant,@Param("now") long now);
    @Update("UPDATE agent_message_receipt SET outcome=#{result},finished_at=#{now} WHERE operation_sha=#{op} AND outcome='SENDING'")
    int finish(@Param("op") String operation,@Param("result") String result,@Param("now") long now);
}
