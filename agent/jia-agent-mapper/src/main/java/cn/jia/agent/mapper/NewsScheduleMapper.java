package cn.jia.agent.mapper;

import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import org.apache.ibatis.annotations.*;
import java.util.List;

public interface NewsScheduleMapper {
    record Fields(String topic, String period, String endDate, String channel, String account) {}
    record Item(String id, long revision, String topic, String period, String endDate, String channel,
                String account, String state, Long nextAt, Long lastAt, String outcome) {}
    record Receipt(String creationHash, String state) {}
    record Dispatch(String owner, String agent, String topic, String period, String endDate,
                    String channel, String account, long nextAt) {}
    record Reminder(String id, String title, int period, Long endTime, int status) {}

    String OWN = "tenant_id=#{s.tenantId} AND client_id=#{s.clientId} AND owner_jiacn=#{s.ownerJiacn}";
    String ITEMS = "SELECT id,revision,topic,period,end_date,channel,account,state,next_at,last_at,outcome "
            + "FROM agent_news_schedule WHERE " + OWN + " AND state!='DELETED'";
    @Select(ITEMS + " ORDER BY created_at DESC,id")
    List<Item> list(@Param("s") OwnerScope s);
    @Select(ITEMS + " AND id=#{id} FOR UPDATE")
    Item lock(@Param("s") OwnerScope s, @Param("id") String id);
    @Select("SELECT creation_hash,state FROM agent_news_schedule WHERE " + OWN + " AND id=#{id}")
    Receipt receipt(@Param("s") OwnerScope s, @Param("id") String id);

    @Select("SELECT i.id " + AgentExternalServicePolicyMapper.BOUND_IDENTITIES + """
            WHERE BINARY i.tenant_id=BINARY #{tenant} AND BINARY i.client_id=BINARY #{client}
              AND BINARY i.owner_jiacn=BINARY #{owner} AND BINARY i.canonical_agent_id=BINARY #{agent}
              AND i.lifecycle_status='ACTIVE' AND i.canonical_type!='SYSTEM' AND BINARY b.persona_code='linchong'
            FOR SHARE
            """)
    Long linchong(@Param("tenant") String tenant, @Param("client") String client,
                  @Param("owner") String owner, @Param("agent") String agent);

    @Insert("""
        INSERT INTO agent_news_schedule(id,tenant_id,client_id,owner_jiacn,agent_id,creation_hash,
            topic,period,end_date,channel,account,state,next_at,created_at)
        VALUES(#{id},#{s.tenantId},#{s.clientId},#{s.ownerJiacn},#{agent},#{hash},
            #{f.topic},#{f.period},#{f.endDate},#{f.channel},#{f.account},'ACTIVE',#{next},#{now})
        """)
    int insert(@Param("s") OwnerScope s, @Param("id") String id, @Param("agent") String agent,
               @Param("hash") String hash, @Param("f") Fields fields, @Param("next") long next, @Param("now") long now);

    @Update("UPDATE agent_news_schedule SET topic=#{f.topic},period=#{f.period},end_date=#{f.endDate},"
            + "channel=#{f.channel},account=#{f.account},state=#{state},next_at=#{next},revision=revision+1 WHERE "
            + OWN + " AND id=#{id} AND revision=#{rev} AND state!='DELETED'")
    int change(@Param("s") OwnerScope s, @Param("id") String id, @Param("rev") long revision,
               @Param("state") String state, @Param("next") Long next, @Param("f") Fields fields);

    @Select("""
        SELECT owner_jiacn,agent_id,topic,period,end_date,channel,account,next_at FROM agent_news_schedule
        WHERE tenant_id=#{tenant} AND client_id=#{client} AND id=#{id} AND state='ACTIVE' AND next_at<=#{now} FOR UPDATE
        """)
    Dispatch due(@Param("tenant") String tenant, @Param("client") String client, @Param("id") String id, @Param("now") long now);
    @Update("UPDATE agent_news_schedule SET next_at=#{next},state=#{state},last_at=#{at},outcome=#{result},"
            + "revision=revision+1 WHERE " + OWN + " AND id=#{id} AND next_at=#{at} AND state='ACTIVE'")
    int advance(@Param("s") OwnerScope s, @Param("id") String id, @Param("at") long at,
                @Param("next") Long next, @Param("state") String state, @Param("result") String result);
    @Update("UPDATE agent_news_schedule SET outcome=#{result} WHERE " + OWN
            + " AND id=#{id} AND last_at=#{at} AND outcome='PENDING' AND state!='DELETED'")
    int finish(@Param("s") OwnerScope s, @Param("id") String id, @Param("at") long at, @Param("result") String result);

    // Only ordinary scheduled reminders. Hall work items have period zero; financial plans are not reminders.
    String REMINDERS = " FROM task_plan WHERE tenant_id=#{s.tenantId} AND client_id=#{s.clientId} AND jiacn=#{s.ownerJiacn} "
            + "AND BINARY tenant_id=BINARY #{s.tenantId} AND BINARY client_id=BINARY #{s.clientId} "
            + "AND BINARY jiacn=BINARY #{s.ownerJiacn} AND type=1 AND period IN (1,2,3,5,6,11,12,13)";
    @Select("SELECT CAST(id AS CHAR),name,period,end_time,status" + REMINDERS + " ORDER BY id DESC")
    List<Reminder> reminders(@Param("s") OwnerScope s);
    @Select("SELECT id" + REMINDERS + " AND id=#{id} AND status=1 FOR UPDATE")
    Long lockReminder(@Param("s") OwnerScope s, @Param("id") long id);
}
