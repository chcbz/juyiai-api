package cn.jia.agent.schedules;

import cn.jia.agent.entity.NativeConversationWorkAvailable;
import cn.jia.agent.service.NativeConversationWorkDiscovery;
import cn.jia.agent.skill.SkillManagementMySqlFixture;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import cn.jia.task.scheduling.ScheduledInvocation;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class SkillEffectWakeMySqlTest extends SkillManagementMySqlFixture {
    @Test void wakeOnlyDueExecutionInCurrentPartition() {
        admin.execute("CREATE DATABASE async_wake CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        var db = new JdbcTemplate(source("async_wake"));
        db.execute("CREATE TABLE agent_personal_workspace_execution(tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,execution_id TEXT,target_agent_id TEXT,execution_protocol_version INT,execution_mode TEXT,execution_state TEXT)");
        db.execute("CREATE TABLE agent_skill_execution(tenant_id TEXT,client_id TEXT,owner_jiacn TEXT,execution_id TEXT,phase TEXT,effects_json JSON)");
        db.execute("INSERT INTO agent_personal_workspace_execution VALUES ('t','c','o','e','a',6,'CONVERSATION','QUEUED'),('t','c','O','e','alias',6,'CONVERSATION','QUEUED'),('t','c','other','e','b',6,'CONVERSATION','QUEUED')");
        db.update("INSERT INTO agent_skill_execution VALUES ('t','c','o','e','WAITING_PROVIDER',?)", "{\"job\":{\"status\":\"ACCEPTED\",\"resumeAt\":4102444800000}}");
        var work = mock(NativeConversationWorkDiscovery.class);
        var job = new SkillEffectWakeJob(db,work,new FixedTenantAdmissionPolicy("t","c"));
        var key = SkillEffectWakeJob.key("c","e");
        var invocation = new ScheduledInvocation("t",key,1);
        assertThrows(IllegalArgumentException.class,()->job.executeScheduled(new ScheduledInvocation("other",key,1)));
        job.executeScheduled(invocation);
        verifyNoInteractions(work);
        db.execute("UPDATE agent_skill_execution SET effects_json=JSON_SET(effects_json,'$.job.resumeAt',1)");
        job.executeScheduled(invocation);
        verify(work).afterCommit(new NativeConversationWorkAvailable("t","c","a"));
        db.execute("UPDATE agent_skill_execution SET effects_json=JSON_SET(effects_json,'$.job.status','SUCCEEDED')");
        job.executeScheduled(invocation);
        verifyNoMoreInteractions(work);
    }
}
