package cn.jia.agent.mapper;

import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import org.apache.ibatis.annotations.*;
import java.util.List;
import java.util.Map;
import cn.jia.agent.service.SkillCanonicalJson;

public interface ToolScheduleMapper {
    record Fields(String input, String period, String endDate, Map<String,String> parameters, Map<String,Object> rule) {
        public Fields(String input,String period,String endDate,Map<String,String> parameters) {
            this(input,period,endDate,parameters,null);
        }
        public String ruleJson(){return rule==null?null:SkillCanonicalJson.write(rule);}
        public String parametersJson(){return parameters==null?null:SkillCanonicalJson.write(parameters);}
    }
    record Item(String id, long revision, String input, String period, String endDate, String parametersJson,
                String state, Long nextAt, Long lastAt, String outcome, String taskId, String agentId,
                String title, String inputLabel, String delivery, String resultSkill, String code, String publicationSha, String ruleJson, long completed) {}
    record Receipt(String creationHash, String state) {}
    record Pin(String payer,String code,String sha,String persona,String title,String inputLabel,String delivery,String resultSkill) {}
    record Dispatch(String owner, String agent, String input, String period, String endDate,
                    long nextAt, String payer, String code, String sha, long revision,String persona,String parametersJson, String ruleJson, long completed, Long previousAt, long createdAt) {}
    record Reminder(String id, String title, int period, Long endTime, int status) {}

    String OWN = "tenant_id=#{s.tenantId} AND client_id=#{s.clientId} AND owner_jiacn=#{s.ownerJiacn}";
    String ITEMS = """
        SELECT id,revision,tool_input,period,end_date,tool_parameters,state,next_at,last_at,
          CASE WHEN outcome='CREATED' THEN COALESCE((SELECT UPPER(o.acceptance_status) FROM agent_quick_tool_order o
             WHERE o.tenant_id=BINARY t.tenant_id AND o.client_id=BINARY t.client_id AND o.owner_jiacn=BINARY t.owner_jiacn
               AND o.task_id=BINARY t.task_id AND o.payer=BINARY t.payer AND o.code=BINARY t.tool_code AND o.publication_sha=BINARY t.publication_sha),outcome)
          ELSE outcome END AS outcome,task_id,agent_id,tool_title,input_label,delivery,result_skill,tool_code AS code,publication_sha AS publicationSha,rule_json,completed
        FROM agent_tool_schedule t WHERE """ + " " + OWN + " AND state!='DELETED'";
    @Select(ITEMS + " ORDER BY created_at DESC,id")
    List<Item> list(@Param("s") OwnerScope s);
    @Select(ITEMS + " AND id=#{id}")
    Item find(@Param("s") OwnerScope s, @Param("id") String id);
    @Select(ITEMS + " AND id=#{id} FOR UPDATE")
    Item lock(@Param("s") OwnerScope s, @Param("id") String id);
    @Select("SELECT creation_hash,state FROM agent_tool_schedule WHERE " + OWN + " AND id=#{id}")
    Receipt receipt(@Param("s") OwnerScope s, @Param("id") String id);

    @Select("SELECT b.persona_code " + AgentExternalServicePolicyMapper.BOUND_IDENTITIES + """
            WHERE BINARY i.tenant_id=BINARY #{tenant} AND BINARY i.client_id=BINARY #{client}
              AND BINARY i.owner_jiacn=BINARY #{owner} AND BINARY i.canonical_agent_id=BINARY #{agent}
              AND i.lifecycle_status='ACTIVE' AND i.canonical_type!='SYSTEM'
            FOR SHARE
            """)
    String persona(@Param("tenant") String tenant, @Param("client") String client,
                  @Param("owner") String owner, @Param("agent") String agent);

    @Select("SELECT i.canonical_agent_id " + AgentExternalServicePolicyMapper.BOUND_IDENTITIES + """
            WHERE BINARY i.tenant_id=BINARY #{s.tenantId} AND BINARY i.client_id=BINARY #{s.clientId}
              AND BINARY i.owner_jiacn=BINARY #{s.ownerJiacn} AND BINARY b.persona_code=BINARY #{persona}
              AND i.lifecycle_status='ACTIVE' AND i.canonical_type!='SYSTEM' LIMIT 2
            """)
    List<String> agents(@Param("s") OwnerScope s,@Param("persona") String persona);

    @Insert("""
        INSERT INTO agent_tool_schedule(id,tenant_id,client_id,owner_jiacn,agent_id,creation_hash,payer,tool_code,publication_sha,
            persona_code,tool_title,input_label,delivery,result_skill,tool_input,period,end_date,tool_parameters,rule_json,state,next_at,created_at)
        VALUES(#{id},#{s.tenantId},#{s.clientId},#{s.ownerJiacn},#{agent},#{hash},#{pin.payer},#{pin.code},#{pin.sha},
            #{pin.persona},#{pin.title},#{pin.inputLabel},#{pin.delivery},#{pin.resultSkill},#{f.input},#{f.period},#{f.endDate},#{f.parametersJson},#{f.ruleJson},'ACTIVE',#{next},#{now})
        """)
    int insert(@Param("s") OwnerScope s, @Param("id") String id, @Param("agent") String agent,
               @Param("hash") String hash, @Param("f") Fields fields, @Param("next") long next, @Param("now") long now,@Param("pin") Pin pin);

    @Select("SELECT payer,tool_code,publication_sha,persona_code,tool_title,input_label,delivery,result_skill FROM agent_tool_schedule WHERE " + OWN + " AND id=#{id}")
    Pin pin(@Param("s") OwnerScope s,@Param("id") String id);

    @Update("UPDATE agent_tool_schedule SET tool_input=#{f.input},period=#{f.period},end_date=#{f.endDate},"
            + "tool_parameters=#{f.parametersJson},rule_json=#{f.ruleJson},state=#{state},next_at=#{next},revision=revision+1 WHERE "
            + OWN + " AND id=#{id} AND revision=#{rev} AND state!='DELETED'")
    int change(@Param("s") OwnerScope s, @Param("id") String id, @Param("rev") long revision,
               @Param("state") String state, @Param("next") Long next, @Param("f") Fields fields);

    @Select("""
        SELECT owner_jiacn,agent_id,tool_input,period,end_date,next_at,payer,tool_code,publication_sha,revision,persona_code,tool_parameters,rule_json,completed,previous_at,created_at FROM agent_tool_schedule
        WHERE tenant_id=#{tenant} AND client_id=#{client} AND id=#{id} AND state='ACTIVE' AND next_at<=#{now} FOR UPDATE
        """)
    Dispatch due(@Param("tenant") String tenant, @Param("client") String client, @Param("id") String id, @Param("now") long now);
    @Update("UPDATE agent_tool_schedule SET task_id=#{task},next_at=#{next},state=#{state},last_at=#{at},outcome=#{result},"
            + "completed=completed+IF(#{result}='CREATED',1,0),previous_at=IF(#{result}='CREATED',#{at},previous_at),"
            + "revision=revision+1 WHERE " + OWN + " AND id=#{id} AND next_at=#{at} AND state='ACTIVE'")
    int advance(@Param("s") OwnerScope s, @Param("id") String id, @Param("at") long at,
                @Param("next") Long next, @Param("state") String state, @Param("result") String result,@Param("task") String task);
    // Only ordinary scheduled reminders. Hall work items have period zero; financial plans are not reminders.
    String REMINDERS = " FROM task_plan WHERE tenant_id=#{s.tenantId} AND client_id=#{s.clientId} AND jiacn=#{s.ownerJiacn} "
            + "AND BINARY tenant_id=BINARY #{s.tenantId} AND BINARY client_id=BINARY #{s.clientId} "
            + "AND BINARY jiacn=BINARY #{s.ownerJiacn} AND type=1 AND period IN (1,2,3,5,6,11,12,13)";
    @Select("SELECT CAST(id AS CHAR),name,period,end_time,status" + REMINDERS + " ORDER BY id DESC")
    List<Reminder> reminders(@Param("s") OwnerScope s);
    @Select("SELECT id" + REMINDERS + " AND id=#{id} AND status=1 FOR UPDATE")
    Long lockReminder(@Param("s") OwnerScope s, @Param("id") long id);
}
