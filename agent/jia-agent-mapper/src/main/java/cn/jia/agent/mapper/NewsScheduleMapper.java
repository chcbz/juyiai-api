package cn.jia.agent.mapper;

import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import org.apache.ibatis.annotations.*;
import java.util.List;

public interface NewsScheduleMapper {
    record Fields(String topic, String period, String endDate, String channel, String account) {}
    record Item(String id, long revision, String topic, String period, String endDate, String channel,
                String account, String state, Long nextAt, Long lastAt, String outcome, String taskId) {}
    record Receipt(String creationHash, String state) {}
    record Pin(String payer,String code,String sha) {}
    record Dispatch(String owner, String agent, String topic, String period, String endDate,
                    long nextAt, String payer, String code, String sha, long revision) {}
    record Pending(String owner,String agent,String channel,String account,String endDate,long at,String taskId,
                   String payer,String code,String sha) {}
    record Result(String status,String bootstrap,String step,String link,String execution,String conversation,
                  String target,String output,String hash) {}
    record Reminder(String id, String title, int period, Long endTime, int status) {}

    String OWN = "tenant_id=#{s.tenantId} AND client_id=#{s.clientId} AND owner_jiacn=#{s.ownerJiacn}";
    String ITEMS = "SELECT id,revision,topic,period,end_date,channel,account,state,next_at,last_at,outcome,task_id "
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
        INSERT INTO agent_news_schedule(id,tenant_id,client_id,owner_jiacn,agent_id,creation_hash,payer,tool_code,publication_sha,
            topic,period,end_date,channel,account,state,next_at,created_at)
        VALUES(#{id},#{s.tenantId},#{s.clientId},#{s.ownerJiacn},#{agent},#{hash},#{pin.payer},#{pin.code},#{pin.sha},
            #{f.topic},#{f.period},#{f.endDate},#{f.channel},#{f.account},'ACTIVE',#{next},#{now})
        """)
    int insert(@Param("s") OwnerScope s, @Param("id") String id, @Param("agent") String agent,
               @Param("hash") String hash, @Param("f") Fields fields, @Param("next") long next, @Param("now") long now,@Param("pin") Pin pin);

    @Select("SELECT payer,tool_code,publication_sha FROM agent_news_schedule WHERE " + OWN + " AND id=#{id}")
    Pin pin(@Param("s") OwnerScope s,@Param("id") String id);

    @Update("UPDATE agent_news_schedule SET topic=#{f.topic},period=#{f.period},end_date=#{f.endDate},"
            + "channel=#{f.channel},account=#{f.account},state=#{state},next_at=#{next},revision=revision+1,"
            + "outcome=IF(outcome='PENDING','STOPPED',outcome) WHERE "
            + OWN + " AND id=#{id} AND revision=#{rev} AND state!='DELETED'")
    int change(@Param("s") OwnerScope s, @Param("id") String id, @Param("rev") long revision,
               @Param("state") String state, @Param("next") Long next, @Param("f") Fields fields);

    @Select("""
        SELECT owner_jiacn,agent_id,topic,period,end_date,next_at,payer,tool_code,publication_sha,revision FROM agent_news_schedule
        WHERE tenant_id=#{tenant} AND client_id=#{client} AND id=#{id} AND state='ACTIVE' AND next_at<=#{now} FOR UPDATE
        """)
    Dispatch due(@Param("tenant") String tenant, @Param("client") String client, @Param("id") String id, @Param("now") long now);
    @Update("UPDATE agent_news_schedule SET task_id=#{task},next_at=#{next},state=#{state},last_at=#{at},outcome=#{result},"
            + "revision=revision+1 WHERE " + OWN + " AND id=#{id} AND next_at=#{at} AND state='ACTIVE'")
    int advance(@Param("s") OwnerScope s, @Param("id") String id, @Param("at") long at,
                @Param("next") Long next, @Param("state") String state, @Param("result") String result,@Param("task") String task);
    @Select("""
        SELECT owner_jiacn,agent_id,channel,account,end_date,last_at,task_id,payer,tool_code,publication_sha
        FROM agent_news_schedule WHERE tenant_id=#{tenant} AND client_id=#{client} AND id=#{id}
          AND last_at=#{at} AND outcome='PENDING' AND state IN ('ACTIVE','ENDED')
        """)
    Pending pending(@Param("tenant") String tenant,@Param("client") String client,@Param("id") String id,@Param("at") long at);

    // Same admitted first turn as ToolOrderAutoAcceptance. Never use a later conversation output.
    @Select("""
        SELECT o.acceptance_status,b.status,s.state,l.state,l.execution_id,s.conversation_id,s.target_agent_id,
               o.accepted_output_id,o.accepted_hash
        FROM agent_quick_tool_order o LEFT JOIN agent_task_bounty_bootstrap_outbox b
          ON b.tenant_id=BINARY o.tenant_id AND b.client_id=BINARY o.client_id AND b.owner_jiacn=BINARY o.owner_jiacn AND b.task_id=BINARY o.task_id
          AND b.source_business_action_id=CONCAT('ASSIGN_AND_START:fixed-tool-',o.operation_sha)
        LEFT JOIN chat_interaction_step s ON s.tenant_id=b.tenant_id AND s.client_id=b.client_id AND s.owner_jiacn=b.owner_jiacn
          AND s.request_id=b.admitted_request_id AND s.conversation_id=b.admitted_conversation_id AND s.task_id=b.task_id
          AND s.assignment_revision=b.assignment_revision AND s.grant_id=b.grant_id AND s.step_number=1 AND s.kind='EXECUTE'
        LEFT JOIN chat_step_execution_link l ON l.tenant_id=s.tenant_id AND l.client_id=s.client_id
          AND l.owner_jiacn=s.owner_jiacn AND l.step_id=s.step_id
        WHERE o.tenant_id=#{s.tenantId} AND o.client_id=#{s.clientId} AND o.owner_jiacn=#{s.ownerJiacn}
          AND o.payer=#{p.payer} AND o.code=#{p.code} AND o.publication_sha=#{p.sha} AND o.task_id=#{p.taskId}
          AND o.price_wen=0 AND o.acceptance_mode='auto'
        """)
    List<Result> results(@Param("s") OwnerScope s,@Param("p") Pending p);

    @Update("UPDATE agent_news_schedule SET outcome=#{result} WHERE " + OWN
            + " AND id=#{id} AND last_at=#{p.at} AND task_id=#{p.taskId} AND outcome=#{expected} AND state!='DELETED'")
    int finish(@Param("s") OwnerScope s,@Param("id") String id,@Param("p") Pending p,
               @Param("expected") String expected,@Param("result") String result);

    // Only ordinary scheduled reminders. Hall work items have period zero; financial plans are not reminders.
    String REMINDERS = " FROM task_plan WHERE tenant_id=#{s.tenantId} AND client_id=#{s.clientId} AND jiacn=#{s.ownerJiacn} "
            + "AND BINARY tenant_id=BINARY #{s.tenantId} AND BINARY client_id=BINARY #{s.clientId} "
            + "AND BINARY jiacn=BINARY #{s.ownerJiacn} AND type=1 AND period IN (1,2,3,5,6,11,12,13)";
    @Select("SELECT CAST(id AS CHAR),name,period,end_time,status" + REMINDERS + " ORDER BY id DESC")
    List<Reminder> reminders(@Param("s") OwnerScope s);
    @Select("SELECT id" + REMINDERS + " AND id=#{id} AND status=1 FOR UPDATE")
    Long lockReminder(@Param("s") OwnerScope s, @Param("id") long id);
}
