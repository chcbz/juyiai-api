package cn.jia.agent.schedules;

import cn.jia.agent.entity.NativeConversationWorkAvailable;
import cn.jia.agent.service.NativeConversationWorkDiscovery;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.ScheduleKey;
import cn.jia.task.scheduling.ScheduledInvocation;
import cn.jia.task.scheduling.ScheduledJobHandler;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** A delayed hint, not execution authority. No provider credentials or payload in the scheduler. */
@Component
@ConditionalOnProperty(name="cyf.task.scheduling.enabled", havingValue="true")
public class SkillEffectWakeJob implements ScheduledJobHandler {
    private static final String HANDLER = "agent.effect-resume";
    private final JdbcTemplate db;
    private final NativeConversationWorkDiscovery work;
    private final FixedTenantAdmissionPolicy scope;

    public SkillEffectWakeJob(JdbcTemplate db, NativeConversationWorkDiscovery work, FixedTenantAdmissionPolicy scope) {
        this.db = db;
        this.work = work;
        this.scope = scope;
    }
    public static ScheduleKey key(String client, String execution) {
        return new ScheduleKey(client, HANDLER, execution, "");
    }
    @Override public String getName() { return HANDLER; }

    @Override @Transactional
    public void executeScheduled(ScheduledInvocation invocation) {
        var key = invocation.key();
        scope.requireAdmitted(invocation.tenantId(), key.clientId());
        var agents = db.queryForList("""
                SELECT e.target_agent_id FROM agent_personal_workspace_execution e
                JOIN agent_skill_execution s USING (tenant_id, client_id, owner_jiacn, execution_id)
                WHERE e.tenant_id=? AND e.client_id=? AND e.execution_id=? AND e.execution_protocol_version=6
                  AND BINARY e.tenant_id=BINARY ? AND BINARY e.client_id=BINARY ? AND BINARY e.execution_id=BINARY ?
                  AND BINARY e.tenant_id=BINARY s.tenant_id AND BINARY e.client_id=BINARY s.client_id
                  AND BINARY e.owner_jiacn=BINARY s.owner_jiacn AND BINARY e.execution_id=BINARY s.execution_id
                  AND e.execution_mode='CONVERSATION' AND e.execution_state='QUEUED' AND s.phase='WAITING_PROVIDER'
                  AND EXISTS (SELECT 1 FROM JSON_TABLE(s.effects_json,'$.*' COLUMNS(
                    state VARCHAR(32) PATH '$.status', due BIGINT PATH '$.resumeAt')) AS p
                    WHERE p.state='ACCEPTED' AND p.due<=?)
                """, String.class, invocation.tenantId(), key.clientId(), key.businessKey(),
                invocation.tenantId(), key.clientId(), key.businessKey(), System.currentTimeMillis());
        for (String agent : agents) {
            work.afterCommit(new NativeConversationWorkAvailable(invocation.tenantId(), key.clientId(), agent));
        }
    }
}
