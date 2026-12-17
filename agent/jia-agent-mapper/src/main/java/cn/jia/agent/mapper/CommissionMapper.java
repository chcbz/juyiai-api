package cn.jia.agent.mapper;

import cn.jia.agent.service.HallRequestDraftService.OwnerScope;
import org.apache.ibatis.annotations.*;
import java.util.List;

/** All resource reads include the owner. A scheduler key may only resolve a due row in the admitted process. */
public interface CommissionMapper {
    record Plan(String id,String owner,String payer,String agent,String bindingSha,long revision,String state,String reason,
                String templateJson,String ruleJson,String digest,String spendId,long spendVersion,Long nextAt,long completed) {}
    record Authority(String id,long version,String resource,String payer,String digest,String currency,long perRun,long monthly,
                     String zone,long effective,long expires,Long terminated) {}
    record Charge(String quote,String payer,Long amount,String state,Long createdAt) {}
    record Allocation(String task,String quote,String payer,long amount,int month,String authority,String zone,
                      String actualQuote,String actualPayer,Long actualAmount,String state,Long createdAt) {}
    record Run(String id,Long scheduledAt,long decidedAt,String decision,String reason,String taskId,String acceptanceStatus,
               String input,String triggerKind,String parentRunId,boolean canRedo) {}
    @Insert("""
        INSERT INTO agent_commission_run(id,tenant_id,client_id,owner_jiacn,plan_kind,plan_id,plan_revision,
          trigger_kind,trigger_key,decided_at,decision,task_id,parent_run_id,snapshot_json,snapshot_sha256,payer_user_id,quote_id,amount_wen)
        VALUES(#{run},#{s.tenantId},#{s.clientId},#{s.ownerJiacn},'COMMISSION',#{p.id},#{p.revision},
          IF(#{parent} IS NULL,'MANUAL','REDO'),#{key},#{now},'CREATED',#{r.task},#{parent},#{snapshot},#{sha},#{r.payer},#{r.quote},#{r.amount})
        """)
    void manual(@Param("s") OwnerScope s,@Param("p") Plan p,@Param("run") String run,@Param("key") String key,
                @Param("parent") String parent,@Param("now") long now,@Param("r") Result result,@Param("snapshot") String snapshot,@Param("sha") String sha);
    String FROM_RUN="""
        FROM agent_commission_run r JOIN agent_commission_plan p
          ON p.id=r.plan_id AND p.tenant_id=r.tenant_id AND p.client_id=r.client_id AND p.owner_jiacn=r.owner_jiacn
        LEFT JOIN agent_task_meta m ON m.tenant_id=BINARY r.tenant_id AND m.client_id=BINARY r.client_id
          AND m.owner_jiacn=BINARY r.owner_jiacn AND m.task_id=BINARY r.task_id AND r.payer_user_id=p.payer_user_id
        WHERE r.tenant_id=#{s.tenantId} AND r.client_id=#{s.clientId} AND r.owner_jiacn=#{s.ownerJiacn}
          AND r.plan_kind='COMMISSION' AND p.payer_user_id=#{payer}
        """;
    String REDO="""
        (p.state IN ('ACTIVE','PAUSED','ENDED') AND (
          (r.decision='REJECTED' AND r.task_id IS NULL AND r.trigger_kind='AUTO') OR
          (r.decision='CREATED' AND BINARY m.reward_status IN ('failed','cancelled') AND EXISTS(
            SELECT 1 FROM economy_task_charge ch WHERE ch.tenant_id=BINARY r.tenant_id AND ch.client_id=BINARY r.client_id
              AND ch.owner_jiacn=BINARY r.owner_jiacn AND ch.task_id=BINARY r.task_id AND ch.quote_id=BINARY r.quote_id
              AND ch.payer_user_id=BINARY r.payer_user_id AND ch.amount_wen=r.amount_wen AND r.amount_wen>0 AND BINARY ch.state='RELEASED'
        """;
    String NO_CHILD="))) AND NOT EXISTS(SELECT 1 FROM agent_commission_run n WHERE n.parent_run_id=r.id)) ";
    @Select("SELECT COUNT(*) "+FROM_RUN+" AND r.plan_id=#{id} AND r.id=#{parent} AND "+REDO+" FOR SHARE"+NO_CHILD+" FOR UPDATE")
    int redoable(@Param("s") OwnerScope s,@Param("payer") String payer,@Param("id") String id,@Param("parent") String parent);
    record Notice(String planId,String runId,String title,String taskId,String status,Long decidedAt) {}
    @Select("""
        SELECT CONCAT('c_',p.id),r.id,JSON_UNQUOTE(JSON_EXTRACT(r.snapshot_json,'$.template.title')),m.task_id,
               IF(r.decision='REJECTED','REJECTED',UPPER(m.reward_status)),r.decided_at
        """+FROM_RUN+"""
        AND (r.decision='REJECTED' OR (r.decision='CREATED' AND m.reward_status IN ('completed','failed','cancelled')))
        ORDER BY r.decided_at DESC,r.id DESC LIMIT 20
        """)
    List<Notice> notices(@Param("s") OwnerScope s,@Param("payer") String payer);
    record Material(String fileId,String name,int version) {}
    String MATERIAL="""
        SELECT f.file_id,f.display_name,f.latest_version FROM agent_personal_workspace_file f
        JOIN agent_personal_workspace_file_version v ON v.file_id=BINARY f.file_id AND v.version=f.latest_version
          AND v.tenant_id=BINARY f.tenant_id AND v.client_id=BINARY f.client_id AND v.owner_jiacn=BINARY f.owner_jiacn
        WHERE f.tenant_id=BINARY #{s.tenantId} AND f.client_id=BINARY #{s.clientId} AND f.owner_jiacn=BINARY #{s.ownerJiacn}
          AND f.source_kind='UPLOAD' AND f.media_family='TEXT' AND f.state='ACTIVE' AND f.latest_version>0
        """;
    @Select(MATERIAL+" ORDER BY f.display_name,f.file_id LIMIT 200")
    List<Material> materials(@Param("s") OwnerScope s);
    @Select(MATERIAL+" AND f.file_id=BINARY #{id} FOR SHARE")
    Material material(@Param("s") OwnerScope s,@Param("id") String id);
    @Select("""
        SELECT r.id,r.scheduled_at,r.decided_at,r.decision,r.reason,m.task_id,UPPER(m.reward_status),
               JSON_UNQUOTE(JSON_EXTRACT(r.snapshot_json,'$.template.title')),r.trigger_kind,r.parent_run_id,
        """+REDO+NO_CHILD+FROM_RUN+"""
          AND (#{filter} IS NULL OR r.decision=#{filter}
            OR (#{filter}='DONE' AND UPPER(m.reward_status) IN ('COMPLETED','ACCEPTED'))
            OR (#{filter}='TODO' AND UPPER(m.reward_status) IN ('REVIEWING','PENDING','PENDING_ACCEPTANCE'))
            OR (#{filter}='FAILED' AND (r.decision='REJECTED' OR UPPER(m.reward_status) IN ('FAILED','CANCELLED','REJECTED'))))
          AND r.plan_id=#{id} AND (#{cursor} IS NULL OR (r.decided_at,r.id) <
              (SELECT c.decided_at,c.id FROM agent_commission_run c WHERE c.id=#{cursor}
               AND c.plan_id=r.plan_id AND c.plan_kind=r.plan_kind AND c.tenant_id=r.tenant_id
               AND c.client_id=r.client_id AND c.owner_jiacn=r.owner_jiacn))
        ORDER BY r.decided_at DESC,r.id DESC LIMIT 21
        """)
    List<Run> history(@Param("s") OwnerScope s,@Param("payer") String payer,@Param("id") String id,@Param("cursor") String cursor,@Param("filter") String filter);
    @Select("SELECT CONCAT('c_',p.id),r.id,JSON_UNQUOTE(JSON_EXTRACT(r.snapshot_json,'$.template.title')),COALESCE(r.scheduled_at,r.decided_at),p.state='DELETED' " + FROM_RUN
            + " AND r.task_id=#{task} AND m.task_id IS NOT NULL")
    ToolScheduleMapper.Source source(@Param("s") OwnerScope s,@Param("payer") String payer,@Param("task") String task);
    record Receipt(String inputHash,String resultJson) {}
    record Result(String task,String quote,String payer,long amount,int month,String method,int fileVersion) {}
    @Select("SELECT SHA2(JSON_ARRAY(i.binding_id,b.bound_at,b.persona_code),256) "+AgentExternalServicePolicyMapper.BOUND_IDENTITIES+"""
        WHERE BINARY i.tenant_id=BINARY #{s.tenantId} AND BINARY i.client_id=BINARY #{s.clientId}
          AND BINARY i.owner_jiacn=BINARY #{s.ownerJiacn} AND BINARY i.canonical_agent_id=BINARY #{agent}
          AND i.lifecycle_status='ACTIVE' AND i.canonical_type!='SYSTEM' FOR SHARE
        """)
    String binding(@Param("s") OwnerScope s,@Param("agent") String agent);
    String OWN=ToolScheduleMapper.OWN;
    String COLS="SELECT id,owner_jiacn,payer_user_id,agent_id,binding_sha256,revision,state,pause_reason,template_json,rule_json,template_sha256,spend_id,spend_version,next_at,completed FROM agent_commission_plan WHERE ";
    @Select(COLS+OWN+" AND id=#{id} FOR UPDATE")
    Plan lock(@Param("s") OwnerScope s,@Param("id") String id);
    @Select(COLS+"tenant_id=#{tenant} AND client_id=#{client} AND id=#{id} AND state='ACTIVE' AND next_at<=#{now} FOR UPDATE")
    Plan due(@Param("tenant") String tenant,@Param("client") String client,@Param("id") String id,@Param("now") long now);
    @Select(COLS+OWN+" AND payer_user_id=#{payer} AND state!='DELETED' ORDER BY created_at DESC,id DESC")
    List<Plan> list(@Param("s") OwnerScope s,@Param("payer") String payer);
    @Insert("""
        INSERT INTO agent_commission_plan (id,tenant_id,client_id,owner_jiacn,payer_user_id,agent_id,binding_sha256,
        revision,state,template_json,rule_json,template_sha256,spend_id,spend_version,next_at,completed,created_at,updated_at)
        VALUES (#{p.id},#{s.tenantId},#{s.clientId},#{s.ownerJiacn},#{p.payer},#{p.agent},#{p.bindingSha},1,'ACTIVE',
        #{p.templateJson},#{p.ruleJson},#{p.digest},#{p.spendId},1,#{p.nextAt},0,#{now},#{now})
        """)
    void create(@Param("s") OwnerScope s,@Param("p") Plan p,@Param("now") long now);
    @Update("UPDATE agent_commission_plan SET revision=revision+1,state=#{state},pause_reason=#{reason},next_at=#{next},"
            +"completed=#{completed},updated_at=#{now},deleted_at=IF(#{state}='DELETED',#{now},NULL),spend_version=#{version},"
            +"template_json=#{p.templateJson},rule_json=#{p.ruleJson},template_sha256=#{p.digest} WHERE "+OWN+" AND id=#{p.id} AND revision=#{p.revision}")
    int move(@Param("s") OwnerScope s,@Param("p") Plan p,@Param("state") String state,@Param("reason") String reason,
             @Param("next") Long next,@Param("completed") long completed,@Param("now") long now,@Param("version") long version);
    @Select("SELECT id,version,resource_id,payer_user_id,scope_sha256,currency,per_run_wen,monthly_wen,budget_zone,effective_at,expires_at,terminated_at "
            +"FROM economy_spend_authorization WHERE "+OWN+" AND id=#{p.spendId} AND version=#{p.spendVersion} AND resource_kind='COMMISSION_PLAN' AND resource_id=#{p.id} FOR UPDATE")
    Authority lockAuthority(@Param("s") OwnerScope s,@Param("p") Plan p);
    @Insert("""
        INSERT INTO economy_spend_authorization (tenant_id,client_id,owner_jiacn,id,version,resource_kind,resource_id,
        payer_user_id,scope_sha256,currency,per_run_wen,monthly_wen,budget_zone,effective_at,expires_at,confirmed_at,confirmation_ref)
        VALUES (#{s.tenantId},#{s.clientId},#{s.ownerJiacn},#{a.id},#{a.version},'COMMISSION_PLAN',#{a.resource},
        #{a.payer},#{a.digest},'WEN',#{a.perRun},#{a.monthly},#{a.zone},#{a.effective},#{a.expires},#{a.effective},#{ref})
        """)
    void authorize(@Param("s") OwnerScope s,@Param("a") Authority a,@Param("ref") String ref);
    @Update("UPDATE economy_spend_authorization SET terminated_at=#{now},termination_reason=#{reason} WHERE "+OWN
            +" AND id=#{p.spendId} AND version=#{p.spendVersion} AND payer_user_id=#{p.payer} AND resource_kind='COMMISSION_PLAN' AND resource_id=#{p.id} AND terminated_at IS NULL")
    int terminate(@Param("s") OwnerScope s,@Param("p") Plan p,@Param("now") long now,@Param("reason") String reason);
    @Select("SELECT quote_id,payer_user_id,amount_wen,state,created_at FROM economy_task_charge WHERE "+OWN+" AND task_id=#{task}")
    Charge charge(@Param("s") OwnerScope s,@Param("task") String task);
    @Select("""
        SELECT r.task_id,r.quote_id,r.payer_user_id,r.amount_wen,r.budget_month,a.id,a.budget_zone,
               c.quote_id AS actual_quote,c.payer_user_id AS actual_payer,c.amount_wen AS actual_amount,c.state,c.created_at
        FROM agent_commission_run r
        LEFT JOIN economy_spend_authorization a ON a.tenant_id=r.tenant_id AND a.client_id=r.client_id
          AND a.owner_jiacn=r.owner_jiacn AND a.id=r.spend_id AND a.version=r.spend_version
          AND a.resource_kind='COMMISSION_PLAN' AND a.resource_id=r.plan_id AND a.payer_user_id=r.payer_user_id AND a.currency='WEN'
        LEFT JOIN economy_task_charge c ON c.tenant_id=BINARY r.tenant_id AND c.client_id=BINARY r.client_id
          AND c.owner_jiacn=BINARY r.owner_jiacn AND c.task_id=BINARY r.task_id
        WHERE r.tenant_id=#{s.tenantId} AND r.client_id=#{s.clientId} AND r.owner_jiacn=#{s.ownerJiacn}
          AND r.plan_kind='COMMISSION' AND r.plan_id=#{id} AND (r.budget_month=#{month} OR r.budget_month IS NULL)
          AND r.trigger_kind='AUTO' AND r.decision='CREATED'
        """)
    List<Allocation> allocations(@Param("s") OwnerScope s,@Param("id") String id,@Param("month") int month);
    @Select("SELECT COUNT(*) FROM agent_commission_run WHERE "+OWN+" AND plan_kind='COMMISSION' AND plan_id=#{p.id} AND trigger_key=CONCAT('AUTO:',#{p.nextAt})")
    int decided(@Param("s") OwnerScope s,@Param("p") Plan p);
    @Select("""
        SELECT COUNT(*) FROM agent_commission_run r LEFT JOIN agent_task_meta m
          ON m.tenant_id=BINARY r.tenant_id AND m.client_id=BINARY r.client_id AND m.owner_jiacn=BINARY r.owner_jiacn AND m.task_id=BINARY r.task_id
        WHERE r.tenant_id=#{s.tenantId} AND r.client_id=#{s.clientId} AND r.owner_jiacn=#{s.ownerJiacn}
          AND r.plan_kind='COMMISSION' AND r.plan_id=#{id} AND r.decision='CREATED'
          AND (m.reward_status IS NULL OR BINARY m.reward_status NOT IN ('reviewing','completed','failed','cancelled','archived'))
        """)
    int inProgress(@Param("s") OwnerScope s,@Param("id") String id);
    @Insert("""
        INSERT INTO agent_commission_run(id,tenant_id,client_id,owner_jiacn,plan_kind,plan_id,plan_revision,
          trigger_kind,trigger_key,scheduled_at,decided_at,decision,reason,task_id,snapshot_json,snapshot_sha256,
          spend_id,spend_version,budget_month,payer_user_id,quote_id,amount_wen)
        VALUES(#{run},#{s.tenantId},#{s.clientId},#{s.ownerJiacn},'COMMISSION',#{p.id},#{p.revision},'AUTO',
          CONCAT('AUTO:',#{p.nextAt}),#{p.nextAt},#{now},#{decision},#{reason},#{result.task},#{snapshot},#{sha},
          IF(#{result.task} IS NULL,NULL,#{p.spendId}),IF(#{result.task} IS NULL,NULL,#{p.spendVersion}),
          #{result.month},#{result.payer},#{result.quote},#{result.amount})
        """)
    void record(@Param("s") OwnerScope s,@Param("p") Plan p,@Param("run") String run,@Param("now") long now,
                @Param("decision") String decision,@Param("reason") String reason,@Param("result") Result result,
                @Param("snapshot") String snapshot,@Param("sha") String sha);
    @Select("SELECT input_hash,result_json FROM agent_command_receipt WHERE "+OWN+" AND operation=#{op} AND resource=#{resource} AND key_hash=#{key}")
    Receipt receipt(@Param("s") OwnerScope s,@Param("op") String op,@Param("resource") String resource,@Param("key") String key);
    @Insert("""
        INSERT INTO agent_command_receipt (tenant_id,client_id,owner_jiacn,operation,resource,key_hash,input_hash,result_json,committed_at)
        VALUES (#{s.tenantId},#{s.clientId},#{s.ownerJiacn},#{op},#{resource},#{key},#{input},#{result},#{now})
        """)
    void receiptOf(@Param("s") OwnerScope s,@Param("op") String op,@Param("resource") String resource,
                   @Param("key") String key,@Param("input") String input,@Param("result") String result,@Param("now") long now);
}
