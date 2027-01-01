package cn.jia.agent.dao.impl.team;

import cn.jia.agent.team.TeamScope;
import cn.jia.agent.team.TeamWakeups.*;
import cn.jia.agent.team.TeamState.*;
import jakarta.inject.Named;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;

/** Exact binary namespace on every access. Callers always lock agent_task_meta first. */
@Named
public class TeamStore {
    private final JdbcTemplate db;
    public TeamStore(JdbcTemplate db) { this.db=db; }
    private static final String S="tenant_id=? AND client_id=? AND owner_jiacn=? AND task_id=?";
    private static final String KEYS="tenant_id,client_id,owner_jiacn,task_id,";
    private static final String RUN="plan_id,generation,assignment_revision,grant_id,grant_version,control_version,event_version,"
            +"paused,initialized,replacement_enabled,changes_used,replacement_version,reserve_transaction_id,allocation_revision,"
            +"allocation_digest,hold_state,blocked_reason,next_wake_at";
    private static Object[] args(TeamScope s,Object... tail) {
        var args=new ArrayList<Object>(List.of(s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId()));
        args.addAll(Arrays.asList(tail));
        return args.toArray();
    }
    private static Object[] values(Run r) {
        return new Object[]{r.planId(),r.generation(),r.assignmentRevision(),r.grantId(),r.grantVersion(),r.controlVersion(),
                r.eventVersion(),r.paused(),r.initialized(),r.replacementEnabled(),r.changes(),r.replacementVersion(),
                r.reserveTransactionId(),r.allocationRevision(),r.allocationDigest(),r.holdState(),r.blockedReason(),r.nextWakeAt()};
    }
    private void change(String sql,Object... args) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource()))
                || db.update(sql,args)!=1) throw new IllegalStateException("Team write outside task transaction or stale CAS");
    }
    private <T> T one(String sql,RowMapper<T> mapper,Object... args) {
        List<T> rows=db.query(sql,mapper,args);
        if (rows.size()>1) throw new IllegalStateException("Ambiguous team fact");
        return rows.isEmpty()?null:rows.getFirst();
    }
    /** First signing holds the task root. Locking a missing run would lock a gap shared with
     * other tasks before the member locks, blocking their INSERT while they hold those members. */
    public boolean hasRun(TeamScope s) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM agent_team_run WHERE "+S+")",
                Boolean.class,args(s)));
    }
    public Run run(TeamScope s) {
        return one("SELECT "+RUN+" FROM agent_team_run WHERE "+S+" FOR UPDATE", (r,i)->new Run(
                r.getString(1),r.getLong(2),r.getLong(3),r.getString(4),r.getLong(5),r.getLong(6),r.getLong(7),
                r.getBoolean(8),r.getBoolean(9),r.getBoolean(10),r.getInt(11),r.getLong(12),r.getString(13),
                r.getLong(14),r.getString(15),r.getString(16),r.getString(17),r.getLong(18)),args(s));
    }
    public void start(TeamScope s,Run r) {
        change("INSERT INTO agent_team_run ("+KEYS+RUN+") VALUES (?,?,?,?,"+"?,".repeat(17)+"?)",args(s,values(r)));
    }
    public void advance(TeamScope s,long previousEventVersion,Run r) {
        if (r.eventVersion()!=Math.incrementExact(previousEventVersion)) throw new IllegalArgumentException("Team version gap");
        var params=new ArrayList<>(Arrays.asList(values(r)));
        params.addAll(Arrays.asList(args(s,previousEventVersion)));
        change("UPDATE agent_team_run SET "+RUN.replace(",","=?,")+"=? WHERE "+S+" AND event_version=?",params.toArray());
    }
    public void plan(TeamScope s,Frozen f,String json,long now) {
        change("INSERT INTO agent_team_plan ("+KEYS+"plan_id,plan_digest,frozen_json,quote_id,expires_at,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                args(s,f.planId(),f.planDigest(),json,f.quote().quoteId(),f.quote().expiresAtMs(),now));
    }
    public String plan(TeamScope s,String planId) {
        return one("SELECT frozen_json FROM agent_team_plan WHERE "+S+" AND plan_id=?",(r,i)->r.getString(1),args(s,planId));
    }
    public void target(TeamScope s,String planId,Target t,String json) {
        change("INSERT INTO agent_team_target ("+KEYS+"plan_id,slot,agent_id,executor_owner_jiacn,binding_id,policy_revision,target_json) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                args(s,planId,t.slot(),t.executor().agentId(),t.executor().ownerJiacn(),t.executor().bindingId(),t.policyRevision(),json));
    }
    public String target(TeamScope s,String planId,Target t) {
        return one("SELECT target_json FROM agent_team_target WHERE "+S
                +" AND plan_id=? AND slot=? AND agent_id=? AND executor_owner_jiacn=? AND binding_id=? AND policy_revision=?",
                (r,i)->r.getString(1),args(s,planId,t.slot(),t.executor().agentId(),t.executor().ownerJiacn(),t.executor().bindingId(),t.policyRevision()));
    }
    public List<NodeRef> refs(TeamScope s,long generation) {
        return db.query("SELECT node_id,work_item_id,adopted_version,reused_from_generation FROM agent_team_node_ref WHERE "+S+" AND generation=? ORDER BY node_id",
                (r,i)->new NodeRef(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),args(s,generation));
    }
    public void ref(TeamScope s,long generation,NodeRef ref) {
        change("INSERT INTO agent_team_node_ref ("+KEYS+"generation,node_id,work_item_id,adopted_version,reused_from_generation) VALUES (?,?,?,?,?,?,?,?,?)",
                args(s,generation,ref.nodeId(),ref.workItemId(),ref.adoptedVersion(),ref.reusedFromGeneration()));
    }
    public void adopt(TeamScope s,long generation,String nodeId,String workId,String version) {
        if (version.isBlank()) throw new IllegalArgumentException("Missing adopted version");
        change("UPDATE agent_team_node_ref SET adopted_version=? WHERE "+S+" AND generation=? AND node_id=? AND work_item_id=? AND adopted_version=''",
                version,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),generation,nodeId,workId);
    }
    public record Operation(String id,String hash,String response,String guard) {}
    public Operation operation(TeamScope s,String actor,String action,String key) {
        return one("SELECT operation_id,request_hash,response_json,read_guard_json FROM agent_team_operation WHERE "+S
                        +" AND actor_id=? AND action_name=? AND idem_key=? FOR UPDATE",
                (r,i)->new Operation(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),args(s,actor,action,key));
    }
    public void receipt(TeamScope s,String actor,String action,String key,Operation op,long now) {
        change("INSERT INTO agent_team_operation ("+KEYS+"actor_id,action_name,idem_key,operation_id,request_hash,response_json,read_guard_json,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                args(s,actor,action,key,op.id(),op.hash(),op.response(),op.guard(),now));
    }
    public record Mandate(String id,long version,String status,String payer,String digest,String request,long expiresAt,String planId,String operationId) {}
    public Mandate mandate(TeamScope s,String id) {
        return one("SELECT mandate_id,mandate_version,mandate_status,payer_id,scope_digest,request_json,expires_at,plan_id,operation_id FROM agent_team_mandate WHERE "+S
                        +(id==null?" AND active_guard=task_id":" AND mandate_id=?")+" FOR UPDATE",
                (r,i)->new Mandate(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getLong(7),r.getString(8),r.getString(9)),
                id==null?args(s):args(s,id));
    }
    public void authorize(TeamScope s,Mandate m) {
        change("INSERT INTO agent_team_mandate ("+KEYS+"mandate_id,mandate_version,mandate_status,payer_id,scope_digest,request_json,expires_at,plan_id,operation_id,recruit_at) VALUES (?,?,?,?,?,1,'ACTIVE',?,?,?,?,'','',?)",
                args(s,m.id(),m.payer(),m.digest(),m.request(),m.expiresAt(),System.currentTimeMillis()));
    }
    public void finish(TeamScope s,Mandate m,String status,String planId,String opId) {
        change("UPDATE agent_team_mandate SET mandate_status=?,mandate_version=mandate_version+1,plan_id=?,operation_id=? WHERE "+S
                        +" AND mandate_id=? AND mandate_version=? AND mandate_status='ACTIVE'",
                status,planId,opId,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),m.id(),m.version());
    }
    /** Read-only scan: the task root, not these rows, is the first lock at consumption. */
    public List<Due> due(String tenant,String client,Kind kind,int limit,long now) {
        String sql=switch(kind) {
            case RECRUIT -> "SELECT owner_jiacn,task_id,mandate_id,mandate_version,recruit_at FROM agent_team_mandate "
                    +"WHERE tenant_id=? AND client_id=? AND mandate_status='ACTIVE' AND recruit_at<=? "
                    +"ORDER BY recruit_at,owner_jiacn,task_id LIMIT ?";
            case INIT -> "SELECT i.owner_jiacn,i.task_id,i.plan_id,i.generation,i.next_wake_at FROM agent_team_intent i "
                    +"JOIN agent_team_run r USING (tenant_id,client_id,owner_jiacn,task_id,plan_id,generation) "
                    +"WHERE i.tenant_id=? AND i.client_id=? AND i.kind='INIT' AND i.completed_at IS NULL AND i.next_wake_at<=? "
                    +"AND r.initialized=0 AND r.hold_state='HELD' AND r.blocked_reason<>'GRANT_REVOKED' "
                    +"ORDER BY i.next_wake_at,i.owner_jiacn,i.task_id LIMIT ?";
        };
        return db.query(sql,(r,i)->new Due(kind,new TeamScope(tenant,client,r.getString(1),r.getString(2)),
                r.getString(3),r.getLong(4),r.getLong(5)),tenant,client,now,limit);
    }
    public boolean pending(Due d) {
        String sql=switch(d.kind()) {
            case RECRUIT -> "SELECT recruit_at FROM agent_team_mandate WHERE "+S+" AND mandate_id=? AND mandate_version=? AND mandate_status='ACTIVE' FOR UPDATE";
            case INIT -> "SELECT next_wake_at FROM agent_team_intent WHERE "+S+" AND plan_id=? AND generation=? AND kind='INIT' AND completed_at IS NULL FOR UPDATE";
        };
        return Objects.equals(d.at(),one(sql,(r,i)->r.getLong(1),args(d.scope(),d.ref(),d.version())));
    }
    public void defer(Due d,long next) {
        String sql=switch(d.kind()) {
            case RECRUIT -> "UPDATE agent_team_mandate SET recruit_at=? WHERE "+S+" AND mandate_id=? AND mandate_version=? AND mandate_status='ACTIVE' AND recruit_at=?";
            case INIT -> "UPDATE agent_team_intent SET next_wake_at=? WHERE "+S+" AND plan_id=? AND generation=? AND kind='INIT' AND completed_at IS NULL AND next_wake_at=?";
        };
        var s=d.scope();
        change(sql,next,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),d.ref(),d.version(),d.at());
    }
    public record Capability(String revision,String routeDigest,boolean recruiter,int quality,int queue) {}
    private static final String CAP_FIELDS="capability_revision,route_digest,can_recruit,quality_score,queue_depth";
    private static final String CAP_ACTIVE=" AND isolated=1 AND enabled=1 AND expires_at>?";
    private static final RowMapper<Capability> CAPABILITY=(r,i)->new Capability(
            r.getString(1),r.getString(2),r.getBoolean(3),r.getInt(4),r.getInt(5));
    public Capability capability(Executor e,String template,String slot,long now,boolean lock) {
        return one("SELECT "+CAP_FIELDS+" FROM agent_team_capability "
                        +"WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND agent_id=? AND binding_id=? AND template_id=? AND slot=?"
                        +CAP_ACTIVE+(lock?" FOR SHARE":""),CAPABILITY,
                e.tenantId(),e.clientId(),e.ownerJiacn(),e.agentId(),e.bindingId(),template,slot,now);
    }
    public record Discovered(Capability capability,String name,long expiresAt) {}
    /** Read only the display name of the exact runtime binding, alongside its eligible slots. */
    public Map<Executor,Map<String,Discovered>> discoverCapabilities(List<Executor> online,String template,List<String> slots,long now) {
        record Row(Executor executor,String slot,Discovered offer) {}
        var result=new HashMap<Executor,Map<String,Discovered>>();
        if (online.isEmpty() || slots.isEmpty()) return result;
        String select="SELECT "+CAP_FIELDS+",c.tenant_id,c.client_id,c.owner_jiacn,c.agent_id,c.binding_id,c.slot,r.name,c.expires_at "
                +"FROM agent_team_capability c JOIN agent_runtime r ON r.agent_id=BINARY c.agent_id AND r.binding_id=c.binding_id "
                +"AND r.tenant_id=BINARY c.tenant_id AND r.client_id=BINARY c.client_id AND r.owner_jiacn=BINARY c.owner_jiacn "
                +"WHERE template_id=? AND slot IN ("+String.join(",",Collections.nCopies(slots.size(),"?"))+")"+CAP_ACTIVE
                +" AND (c.tenant_id,c.client_id,c.owner_jiacn,c.agent_id,c.binding_id) IN (";
        for (int start=0;start<online.size();start+=128) {
            var batch=online.subList(start,Math.min(start+128,online.size()));
            var params=new ArrayList<Object>();
            params.add(template); params.addAll(slots); params.add(now);
            for (var e:batch) Collections.addAll(params,e.tenantId(),e.clientId(),e.ownerJiacn(),e.agentId(),e.bindingId());
            var rows=db.query(select+String.join(",",Collections.nCopies(batch.size(),"(?,?,?,?,?)"))+")",
                    (r,i)->new Row(new Executor(r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getLong(10)),
                            r.getString(11),new Discovered(CAPABILITY.mapRow(r,i),r.getString(12),r.getLong(13))),params.toArray());
            for (var row:rows) result.computeIfAbsent(row.executor(),ignored->new HashMap<>()).put(row.slot(),row.offer());
        }
        return result;
    }
    public void intent(TeamScope s,Run r,String kind,String ref,long now) {
        change("INSERT INTO agent_team_intent ("+KEYS+"plan_id,generation,event_version,kind,ref_id,next_wake_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                args(s,r.planId(),r.generation(),r.eventVersion(),kind,ref,now));
    }
    public void acknowledge(TeamScope s,String planId,long generation,long eventVersion,String kind,String ref,long now) {
        change("UPDATE agent_team_intent SET completed_at=?,ref_id=? WHERE "+S+" AND plan_id=? AND generation=? AND event_version=? AND kind=? AND completed_at IS NULL",
                now,ref,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),planId,generation,eventVersion,kind);
    }
    /** Can be used even before the additive tables exist. Never infer a marker from legacy collaboration_mode alone. */
    public boolean marked(TeamScope s) {
        return Boolean.TRUE.equals(one("SELECT EXISTS(SELECT 1 FROM agent_task_execution_grant WHERE "+S
                        +" AND BINARY tenant_id=BINARY ? AND BINARY client_id=BINARY ? AND BINARY owner_jiacn=BINARY ? AND BINARY task_id=BINARY ?"
                        +" AND BINARY policy_revision=BINARY 'TEAM_PLAN_1')",(r,i)->r.getBoolean(1),args(s,args(s))));
    }
    public void basis(TeamScope s,long generation,String kind,String ref,String digest,String json,long now) {
        change("INSERT INTO agent_team_basis ("+KEYS+"generation,kind,ref_id,digest,basis_json,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                args(s,generation,kind,ref,digest,json,now));
    }
    public String basis(TeamScope s,long generation,String kind,String ref) {
        return one("SELECT basis_json FROM agent_team_basis WHERE "+S+" AND generation=? AND kind=? AND ref_id=?",
                (r,i)->r.getString(1),args(s,generation,kind,ref));
    }
    public boolean asked(TeamScope s,long generation,String digest) {
        return Boolean.TRUE.equals(one("SELECT EXISTS(SELECT 1 FROM agent_team_basis WHERE "+S+" AND generation=? AND kind='QUESTION' AND digest=?)",
                (r,i)->r.getBoolean(1),args(s,generation,digest)));
    }
    public String pendingQuestion(TeamScope s,long generation) {
        return one("SELECT q.basis_json FROM agent_team_basis q WHERE "+S+" AND generation=? AND kind='QUESTION' AND NOT EXISTS ("
                        +"SELECT 1 FROM agent_team_basis d WHERE d.tenant_id=q.tenant_id AND d.client_id=q.client_id AND d.owner_jiacn=q.owner_jiacn "
                        +"AND d.task_id=q.task_id AND d.generation=q.generation AND d.kind='DECISION' AND d.ref_id=q.ref_id)",
                (r,i)->r.getString(1),args(s,generation));
    }
    public String delivery(TeamScope s,long generation) {
        return one("SELECT basis_json FROM agent_team_basis WHERE "+S+" AND final_guard=?",(r,i)->r.getString(1),args(s,generation));
    }
    public String ownerThread(TeamScope s) {
        return one("SELECT ref_id FROM agent_team_intent WHERE "+S+" AND kind='INIT' AND completed_at IS NOT NULL ORDER BY event_version DESC LIMIT 1",
                (r,i)->r.getString(1),args(s));
    }
    public String initializedThread(TeamScope s,String planId,long generation) {
        return one("SELECT ref_id FROM agent_team_intent WHERE "+S+" AND plan_id=? AND generation=? AND kind='INIT' AND completed_at IS NOT NULL",
                (r,i)->r.getString(1),args(s,planId,generation));
    }
    public void initialize(TeamScope s,String planId,long generation,String thread,long now) {
        change("UPDATE agent_team_intent SET completed_at=?,ref_id=? WHERE "+S+" AND plan_id=? AND generation=? AND kind='INIT' AND completed_at IS NULL",
                now,thread,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),planId,generation);
    }
    public void assign(TeamScope s,long taskVersion,String lead,int members,long now) {
        change("UPDATE agent_task_meta SET assigned_agent_id=?,coordinator_agent_id=?,max_agents=?,assigned_at=?,update_time=?,"
                        +"collaboration_mode='team',reward_status='assigned',task_version=task_version+1 WHERE "+S
                        +" AND BINARY tenant_id=BINARY ? AND BINARY client_id=BINARY ? AND BINARY owner_jiacn=BINARY ? AND BINARY task_id=BINARY ?"
                        +" AND task_version=? AND reward_status='open' AND collaboration_mode='single' AND assigned_agent_id IS NULL",
                lead,lead,members,now,now,s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),s.tenantId(),s.clientId(),s.ownerJiacn(),s.taskId(),taskVersion);
    }
}
