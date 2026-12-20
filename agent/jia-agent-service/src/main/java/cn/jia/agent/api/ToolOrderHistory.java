package cn.jia.agent.api;

import cn.jia.agent.hosting.HostingRentHttp.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import static cn.jia.agent.position.PositionSkillException.require;

/** Read-only payer projection. Neither a task identifier nor a cursor is authorization. */
final class ToolOrderHistory {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int SIZE = 20;
    record Item(String code, String taskId, String publicationSha, String title, String phase, long createdAt, boolean readOnly) {}
    record History(String title, String conversationId, String acceptedOutputId, String acceptedHash) {}
    record Input(String fileId, String version) {}
    record Detail(String code, String taskId, String publicationSha, long priceWen, String acceptanceMode,
                  String acceptanceStatus, String acceptedOutputId, boolean readOnly,
                  @JsonInclude(JsonInclude.Include.NON_NULL) History history,
                  @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Input> inputRefs) {}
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

    // Legacy orders have no draft bit. Never present an unverified pin as a publication.
    // The acceptance and original admission bind one output, not the whole conversation.
    private static History history(String acceptance, String state, String admission, String conversation,
                                   String outputId, String hash) {
        if (!"accepted".equals(acceptance) || !"RESULT_COMMITTED".equals(state) || !"ADMITTED".equals(admission)
                || conversation == null || conversation.isBlank() || outputId == null || outputId.isBlank()
                || hash == null || !hash.matches("[0-9a-f]{64}")) return null;
        return new History("历史成果",conversation,outputId,hash);
    }

    private record Recovery(boolean current, History history, String inputs) {}

    static Detail detail(JdbcTemplate db, Actor actor, PublishedToolOrders.Receipt order) {
        var rows = db.query("SELECT " + SNAPSHOT + " AS pin,c.input_refs_json,s.state,b.status,b.admitted_conversation_id,o.accepted_hash "
                        + "FROM agent_quick_tool_order o " + CREATION + PUBLICATION + ACTIVITY + OWNER
                        + " AND o.code=? AND o.task_id=? AND o.publication_sha=?",
                (rs,n) -> {
                    boolean current = currentTitle(order.publicationSha(),rs.getString(1)) != null;
                    return new Recovery(current,current ? null : history(order.acceptanceStatus(),rs.getString(3),
                            rs.getString(4),rs.getString(5),order.acceptedOutputId(),rs.getString(6)),current ? rs.getString(2) : null);
                },actor.tenantId(),actor.clientId(),actor.ownerJiacn(),actor.actorId(),order.code(),order.taskId(),order.publicationSha());
        var recovery = rows.size()==1 ? rows.getFirst() : new Recovery(false,null,null);
        var refs = recovery.current() ? inputs(db,actor,order.taskId(),recovery.inputs()) : List.<Input>of();
        return new Detail(order.code(),order.taskId(),order.publicationSha(),order.priceWen(),order.acceptanceMode(),
                order.acceptanceStatus(),order.acceptedOutputId(),recovery.history()!=null,recovery.history(),refs);
    }

    // Receipt references are immutable but not an ACL. Use only the intersection with
    // active original task INPUT links, active owner files and exact extant versions.
    // A missing item must not shift the identity of the first material in a sequence.
    private static List<Input> inputs(JdbcTemplate db, Actor a, String task, String raw) {
        if (raw == null) return List.of();
        var array = JSON.readTree(raw);
        if (!array.isArray() || array.isEmpty() || array.size()>32) return List.of();
        var original = new LinkedHashSet<Input>();
        for (var node : array) {
            var id = node.get("fileId"); var version = node.get("version");
            if (node.size()!=2 || id==null || !id.isTextual() || id.textValue().isBlank() || id.textValue().length()>100
                    || version==null || !version.isIntegralNumber() || !version.canConvertToInt() || version.intValue()<1
                    || !original.add(new Input(id.textValue(),Integer.toString(version.intValue())))) return List.of();
        }
        var linked = db.query("""
                SELECT l.file_id,l.file_version FROM agent_personal_workspace_task_file_link l
                JOIN agent_personal_workspace_file f ON f.tenant_id=BINARY l.tenant_id AND f.client_id=BINARY l.client_id
                  AND f.owner_jiacn=BINARY l.owner_jiacn AND f.file_id=BINARY l.file_id AND f.state='ACTIVE'
                JOIN agent_personal_workspace_file_version v ON v.tenant_id=BINARY l.tenant_id AND v.client_id=BINARY l.client_id
                  AND v.owner_jiacn=BINARY l.owner_jiacn AND v.file_id=BINARY l.file_id AND v.version=l.file_version
                WHERE l.tenant_id=BINARY ? AND l.client_id=BINARY ? AND l.owner_jiacn=BINARY ? AND l.task_id=BINARY ?
                  AND l.link_role='INPUT' AND l.link_state='ACTIVE'
                """, (rs,n)->new Input(rs.getString(1),rs.getString(2)),a.tenantId(),a.clientId(),a.ownerJiacn(),task);
        return linked.containsAll(original) ? List.copyOf(original) : List.of();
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
                   s.state,b.admitted_conversation_id,o.activity_waiting,b.status,o.accepted_output_id,o.accepted_hash,
            """ + SNAPSHOT + " FROM (" + """
              SELECT c.id,c.operation_id,c.created_at,o.operation_sha,o.code,o.task_id,o.publication_sha,
                     o.tenant_id,o.client_id,o.owner_jiacn,o.acceptance_status,o.activity_waiting,o.accepted_output_id,o.accepted_hash
              FROM agent_quick_tool_order o
            """ + CREATION + OWNER + " AND c.id<? ORDER BY c.id DESC LIMIT ?) o " + PUBLICATION + ACTIVITY + " ORDER BY o.id DESC",
            (rs,n) -> {
                String sha = rs.getString(4), title = currentTitle(sha,rs.getString(13));
                boolean readOnly = title == null;
                if (readOnly) {
                    var old = history(rs.getString(6),rs.getString(7),rs.getString(10),rs.getString(8),rs.getString(11),rs.getString(12));
                    if (old == null) return new Candidate(rs.getString(1),null);
                    title = old.title();
                }
                String phase = ToolOrderActivityController.phase(rs.getString(6),rs.getString(7),rs.getString(8),rs.getBoolean(9),rs.getString(10));
                return new Candidate(rs.getString(1),new Item(rs.getString(2),rs.getString(3),sha,title,phase,rs.getLong(5),readOnly));
            }, a.tenantId(), a.clientId(), a.ownerJiacn(), a.actorId(), bound, SIZE+1);
        return new Page(rows.stream().limit(SIZE).map(Candidate::item).filter(java.util.Objects::nonNull).toList(),
                System.currentTimeMillis(), rows.size()>SIZE ? rows.get(SIZE-1).cursor() : null);
    }
}
