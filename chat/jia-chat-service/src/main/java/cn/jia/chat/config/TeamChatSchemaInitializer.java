package cn.jia.chat.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Server-only anchors: arbitrary chat metadata must never count as an action or a formal source. */
@Component
@ConditionalOnProperty(prefix="cyf.team", name="enabled", havingValue="true")
public final class TeamChatSchemaInitializer implements InitializingBean {
    private final JdbcTemplate jdbc;
    public TeamChatSchemaInitializer(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @Override public void afterPropertiesSet() {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS chat_team_message (
                tenant_id VARCHAR(50) NOT NULL, client_id VARCHAR(50) NOT NULL,
                owner_jiacn VARCHAR(50) NOT NULL, task_id VARCHAR(100) NOT NULL,
                action_name VARCHAR(24) NOT NULL, action_key VARCHAR(100) NOT NULL,
                conversation_id BIGINT NOT NULL, lifecycle_generation BIGINT NOT NULL,
                message_id BIGINT NOT NULL, request_hash CHAR(64) NOT NULL,
                message_hash CHAR(64) NOT NULL, receipt_json TEXT NOT NULL,
                PRIMARY KEY (tenant_id,client_id,owner_jiacn,task_id,action_name,action_key),
                UNIQUE KEY uk_chat_team_message(message_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin
            """);
    }
}
