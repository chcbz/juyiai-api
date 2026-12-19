package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import static cn.jia.agent.position.PositionSkillException.require;

/** Read-only payer projection. Neither a task identifier nor a cursor is authorization. */
final class ToolOrderHistory {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int SIZE = 20;
    record Item(String code, String taskId, String publicationSha, String title, String phase, long createdAt) {}
    record Page(List<Item> items, long serverTime, @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS) String nextCursor) {}
    private record Candidate(String cursor, Item item) {}

    // The committed task creation receipt is inserted in the same transaction as the order.
    // Its random operation id is an opaque cursor; its internal sequence never leaves SQL.
    static final String CREATION = """
        JOIN agent_task_creation_operation c ON c.tenant_id=BINARY o.tenant_id AND c.client_id=BINARY o.client_id
          AND c.owner_jiacn=BINARY o.owner_jiacn AND c.task_id=BINARY o.task_id
          AND c.idempotency_key=BINARY CONCAT('tool-',o.operation_sha) AND c.operation_state='COMMITTED' AND c.created_at>0
        """;
    static final String OWNER = """
        WHERE o.tenant_id=? AND o.client_id=? AND o.owner_jiacn=? AND o.payer=?
        """;
    static final String ACTIVITY = """
        LEFT JOIN agent_task_bounty_bootstrap_outbox b ON b.task_id=BINARY o.task_id AND b.tenant_id=BINARY o.tenant_id
          AND b.client_id=BINARY o.client_id AND b.owner_jiacn=BINARY o.owner_jiacn
          AND b.source_business_action_id=CONCAT('ASSIGN_AND_START:fixed-tool-',o.operation_sha)
        LEFT JOIN chat_interaction_step s ON s.task_id=b.task_id AND s.tenant_id=b.tenant_id AND s.client_id=b.client_id
          AND s.owner_jiacn=b.owner_jiacn AND s.conversation_id=b.admitted_conversation_id AND s.request_id=b.admitted_request_id
          AND s.assignment_revision=b.assignment_revision AND s.grant_id=b.grant_id AND s.step_number=1
        """;
    // Only a published, immediately openable task has a recovery page. A schedule-only
    // publication opens a configuration form, not this order. Never read draft_json.
    static final String PUBLICATION = """
        LEFT JOIN agent_quick_tool t ON t.code=o.code AND t.tenant_id=o.tenant_id AND t.client_id=o.client_id
          AND JSON_UNQUOTE(JSON_EXTRACT(t.published_json,'$.operation'))='task'
          AND JSON_TYPE(JSON_EXTRACT(t.published_json,'$.files'))='OBJECT'
          AND (JSON_EXTRACT(t.published_json,'$.schedulePersona') IS NULL
               OR JSON_EXTRACT(t.published_json,'$.executionModes')=JSON_ARRAY('immediate','scheduled'))
        """;
    static final String SNAPSHOT = "CAST(JSON_EXTRACT(t.published_json,'$.publication') AS CHAR CHARACTER SET utf8mb4)";

    static String currentTitle(String sha, String snapshot) {
        if (snapshot == null) return null;
        Object pin = JSON.readValue(snapshot, Object.class);
        // Draft pins hash a domain-separated list; a publication is a canonical object.
        if (!(pin instanceof Map<?,?> publication) || !(publication.get("title") instanceof String title)
                || title.isBlank() || !PublishedToolOrders.digest(publication).equals(sha)) return null;
        return title;
    }

    static Page page(JdbcTemplate db, Actor a, String before) {
        long bound = Long.MAX_VALUE;
        if (before != null) {
            require(before.matches("atco2?_[0-9a-f]{32}"),400,"INVALID_TOOL_HISTORY_CURSOR");
            var ids = db.queryForList("SELECT c.id FROM agent_quick_tool_order o " + CREATION + OWNER + " AND c.operation_id=?",
                    Long.class, a.tenantId(), a.clientId(), a.ownerJiacn(), a.actorId(), before);
            require(ids.size()==1,400,"INVALID_TOOL_HISTORY_CURSOR");
            bound = ids.getFirst();
        }
        // Bound the payer's candidates BEFORE loading publication JSON or joining activity.
        // Advance by candidates even if a whole page is now withdrawn or superseded.
        var rows = db.query("""
            SELECT o.operation_id,o.code,o.task_id,o.publication_sha,o.created_at,o.acceptance_status,
                   s.state,b.admitted_conversation_id,o.activity_waiting,b.status,
            """ + SNAPSHOT + " FROM (" + """
              SELECT c.id,c.operation_id,c.created_at,o.operation_sha,o.code,o.task_id,o.publication_sha,
                     o.tenant_id,o.client_id,o.owner_jiacn,o.acceptance_status,o.activity_waiting
              FROM agent_quick_tool_order o
            """ + CREATION + OWNER + " AND c.id<? ORDER BY c.id DESC LIMIT ?) o " + PUBLICATION + ACTIVITY + " ORDER BY o.id DESC",
            (rs,n) -> {
                String sha = rs.getString(4), title = currentTitle(sha,rs.getString(11));
                String phase = ToolOrderActivityController.phase(rs.getString(6),rs.getString(7),rs.getString(8),rs.getBoolean(9),rs.getString(10));
                return new Candidate(rs.getString(1), title == null ? null : new Item(rs.getString(2),rs.getString(3),sha,title,phase,rs.getLong(5)));
            }, a.tenantId(), a.clientId(), a.ownerJiacn(), a.actorId(), bound, SIZE+1);
        return new Page(rows.stream().limit(SIZE).map(Candidate::item).filter(java.util.Objects::nonNull).toList(),
                System.currentTimeMillis(), rows.size()>SIZE ? rows.get(SIZE-1).cursor() : null);
    }
}
