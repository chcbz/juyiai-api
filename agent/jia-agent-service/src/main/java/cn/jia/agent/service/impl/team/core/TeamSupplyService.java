package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.team.TeamJson;
import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.hosting.HostingRentApplicationException;
import cn.jia.agent.service.AgentHostingWorkAdmission;
import cn.jia.agent.service.AgentIdentityService;
import cn.jia.agent.service.AgentTaskExecutionGrantService.Scope;
import cn.jia.agent.service.impl.AgentServiceImpl.AgentBizException;
import cn.jia.agent.team.TeamPlan;
import cn.jia.agent.team.TeamScope;
import cn.jia.agent.team.TeamState.Executor;
import cn.jia.economy.service.EconomyScope;
import cn.jia.economy.task.TaskBillingException;
import cn.jia.economy.task.TeamEarnings;
import cn.jia.economy.task.TeamOfferPublication;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamSupplyApproval.*;

/** Provider consent only. Never toggles public assignment policy or touches existing orders. */
@Service
@Profile("grey & !prod & !production")
@ConditionalOnProperty(name="cyf.team.supply.enabled",havingValue="true")
@Transactional(rollbackFor=Exception.class)
public class TeamSupplyService {
    public interface Evidence { String verifiedRoute(Executor actor,String template); }
    private final JdbcTemplate db;
    private final Environment env;
    private final AgentIdentityService identities;
    private final AgentHostingWorkAdmission hosting;
    private final ObjectProvider<Evidence> evidence;
    private final ObjectProvider<TeamOfferPublication> publication;
    private final ObjectProvider<TeamEarnings> earnings;
    public TeamSupplyService(JdbcTemplate db,Environment env,AgentIdentityService identities,AgentHostingWorkAdmission hosting,
                             ObjectProvider<Evidence> evidence,ObjectProvider<TeamOfferPublication> publication,
                             ObjectProvider<TeamEarnings> earnings) {
        this.db=db; this.env=env; this.identities=identities; this.hosting=hosting;
        this.evidence=evidence; this.publication=publication; this.earnings=earnings;
    }

    public Map<String,Object> receipt(Scope owner,String agent,String approvalId,String key) {
        key(key);
        require(approvalId!=null && approvalId.matches(ID));
        lock(owner,agent);
        var prior=byKey(owner,key);
        if (prior==null || !agent.equals(prior.agent()) || !approvalId.equals(prior.approvalId())) throw missing();
        binding(owner,agent,prior.binding());
        return prior.view();
    }
    // The identity lock serializes one Agent, the control row fences publication, and the receipt
    // key is unique per owner. Missing rows must not gap-lock another provider's first insertion.
    @Transactional(isolation=Isolation.READ_COMMITTED,rollbackFor=Exception.class)
    public Map<String,Object> write(Scope owner,String agent,String approvalId,String key,String approvalDigest,
                                    long expectedRevision,boolean accepted) {
        key(key);
        require(approvalDigest!=null && approvalDigest.matches("[0-9a-f]{64}") && expectedRevision>=0 && expectedRevision<Long.MAX_VALUE);
        require(approvalId!=null && approvalId.matches(ID));
        lock(owner,agent);
        String hash=TeamJson.digest(List.of(owner,agent,approvalId,approvalDigest,expectedRevision,accepted));
        var prior=byKey(owner,key);
        if (prior!=null) {
            if (!prior.hash().equals(hash)) throw new TeamFailure("KEY_REUSED");
            binding(owner,agent,prior.binding());
            return prior.view();
        }
        TeamSupplyApproval a;
        int bps;
        if (accepted) {
            a=approved(owner,agent,approvalId);
            bps=tariff(owner,a).orElseThrow(TeamFailure::unavailable);
        } else {
            // Withdrawal uses the consented snapshot even after delisting, expiry or fee rotation.
            var original=original(owner,agent,approvalId,approvalDigest,expectedRevision);
            a=original.approval(); bps=original.bps();
            if (!agent.equals(a.member().agentId()) || !owner.ownerJiacn().equals(a.member().ownerJiacn())
                    || !approvalId.equals(a.id())) throw stale();
            binding(owner,agent,a.member().bindingId());
        }
        if (!approvalDigest.equals(a.digest(owner,bps))) throw stale();
        var current=latest(owner,a.member().agentId(),a.member().bindingId(),a.template(),a.member().slot());
        if (expectedRevision!=current.revision() || !accepted && !approvalDigest.equals(current.digest())) throw stale();
        if (accepted) project(a.actor(owner),a);
        TeamOfferPublication.Published offer;
        try {
            offer=unique(publication).append(new EconomyScope(owner.tenantId(),owner.clientId()),a.template(),a.member(),
                    expectedRevision,a.feeRevision(),a.gross(),a.until(),accepted);
        } catch (TaskBillingException conflict) { throw stale(); }
        if (offer==null || !TeamPlan.id(offer.offerId()) || offer.revision()!=expectedRevision+1) throw unavailable();
        if (accepted && a.until()<=System.currentTimeMillis()) throw stale();
        if (db.update("INSERT INTO agent_team_supply_receipt (tenant_id,client_id,owner_jiacn,idem_key,request_hash,agent_id,"
                        +"binding_id,approval_id,approval_digest,approval_json,fee_bps,template_id,slot,offer_id,revision_no,accepted,created_at) "
                        +"VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",owner.tenantId(),owner.clientId(),owner.ownerJiacn(),key,hash,agent,
                a.member().bindingId(),approvalId,approvalDigest,TeamJson.canonical(a.fields()),bps,a.template(),a.member().slot(),
                offer.offerId(),offer.revision(),accepted,System.currentTimeMillis())!=1) throw unavailable();
        return new Receipt(agent,a.member().bindingId(),approvalId,approvalDigest,offer.revision(),accepted,hash).view();
    }

    private static void key(String key) { require(key!=null && key.matches("[!-~]{16,100}")); }
    private String get(String key) { return env.getProperty("cyf.team."+key,""); }
    private List<String> allowlist(String key,String pattern) {
        var values=List.of(get(key).split(",",-1));
        if (new HashSet<>(values).size()!=values.size() || values.stream().anyMatch(v->!v.matches(pattern))) throw unavailable();
        return values;
    }
    private static <T> T unique(ObjectProvider<T> provider) {
        var beans=provider.stream().limit(2).toList();
        if (beans.size()!=1) throw unavailable();
        return beans.getFirst();
    }
    private void lock(Scope owner,String agent) {
        require(agent!=null && agent.matches(AGENT));
        if (owner==null || !env.matchesProfiles("grey & !prod & !production") || !"true".equals(get("supply.enabled"))) throw unavailable();
        var tasks=allowlist("grey-task-ids","[A-Za-z0-9][A-Za-z0-9._:-]{0,99}");
        TeamScope scope;
        try { scope=new TeamScope(owner.tenantId(),owner.clientId(),owner.ownerJiacn(),tasks.getFirst()); }
        catch (IllegalArgumentException invalidOwner) { throw missing(); }
        if (!TeamPolicy.isolatedScope(env,scope) || !allowlist("grey-policy-agent-ids",AGENT).contains(agent)) throw unavailable();
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !TransactionSynchronizationManager.hasResource(Objects.requireNonNull(db.getDataSource()))) throw unavailable();
        try {
            if (!List.of(agent).equals(identities.lockActiveCanonicalAgentIdsInScope(owner.tenantId(),owner.clientId(),
                    owner.ownerJiacn(),List.of(agent)))) throw missing();
        } catch (AgentBizException denied) { throw missing(); }
    }
    private void binding(Scope owner,String agent,long binding) {
        try {
            var identity=identities.requireActiveIdentityForBinding(owner.tenantId(),owner.clientId(),owner.ownerJiacn(),binding,agent);
            if (identity==null || !Objects.equals(identity.getBindingId(),binding) || !agent.equals(identity.getCanonicalAgentId())
                    || !owner.tenantId().equals(identity.getTenantId()) || !owner.clientId().equals(identity.getClientId())
                    || !owner.ownerJiacn().equals(identity.getOwnerJiacn())) throw missing();
        } catch (AgentBizException denied) { throw missing(); }
    }
    private TeamSupplyApproval approved(Scope owner,String agent,String approvalId) {
        var a=approvals(owner,agent).stream().filter(row->row.id().equals(approvalId)).findFirst().orElseThrow(TeamFailure::missing);
        binding(owner,agent,a.member().bindingId());
        return a;
    }
    private OptionalInt tariff(Scope owner,TeamSupplyApproval a) {
        var rates=db.queryForList("SELECT fee_bps FROM economy_team_fee WHERE tenant_id=? AND client_id=? AND fee_revision=? FOR SHARE",
                Integer.class,owner.tenantId(),owner.clientId(),a.feeRevision());
        if (rates.isEmpty()) return OptionalInt.empty();
        if (rates.size()!=1 || rates.getFirst()<0 || rates.getFirst()>=10000) throw unavailable();
        return OptionalInt.of(rates.getFirst());
    }
    private record Receipt(String agent,long binding,String approvalId,String digest,long revision,boolean accepted,String hash) {
        Map<String,Object> view() {
            return Map.of("agentId",agent,"approvalId",approvalId,"approvalDigest",digest,"revision",Long.toString(revision),"accepted",accepted);
        }
    }
    private static final String RECEIPTS=" FROM agent_team_supply_receipt WHERE tenant_id=? AND client_id=? AND owner_jiacn=? ";
    private Receipt byKey(Scope owner,String key) {
        var rows=db.query("SELECT agent_id,binding_id,approval_id,approval_digest,revision_no,accepted,request_hash"+RECEIPTS
                        +"AND idem_key=? FOR UPDATE",(r,i)->new Receipt(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),
                        r.getLong(5),r.getBoolean(6),r.getString(7)),owner.tenantId(),owner.clientId(),owner.ownerJiacn(),key);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private record Original(TeamSupplyApproval approval,int bps) {}
    private Original original(Scope owner,String agent,String approvalId,String digest,long revision) {
        var rows=db.query("SELECT approval_json,fee_bps"+RECEIPTS+"AND agent_id=? AND approval_id=? AND approval_digest=? "
                        +"AND revision_no=? AND accepted=1 FOR SHARE",
                (r,i)->new Original(TeamSupplyApproval.parse(TeamJson.object(r.getString(1))),r.getInt(2)),
                owner.tenantId(),owner.clientId(),owner.ownerJiacn(),agent,approvalId,digest,revision);
        if (rows.size()!=1) throw stale();
        return rows.getFirst();
    }

    private static final String PROTOCOL="team-node-1";
    private static final String CAPABILITY=" WHERE tenant_id=? AND client_id=? AND owner_jiacn=? AND agent_id=? AND binding_id=? AND template_id=? AND slot=?";
    private record Capability(String revision,String route,int isolated,int enabled,int recruiter,int quality,int queue,long until) {}
    private void project(Executor e,TeamSupplyApproval a) {
        long now=System.currentTimeMillis();
        var allowed=allowlist("templates","[a-z-]+:[0-9]+");
        if (!"true".equals(get("enabled")) || !"true".equals(get("dispatch-enabled")) || !a.feeRevision().equals(get("fee-revision"))
                || !allowed.contains(a.template()) || !TeamTemplates.ALL.stream().map(TeamTemplates.Template::id).toList().containsAll(allowed)) throw unavailable();
        if (a.until()<=now || a.capabilityUntil()>now+365L*86_400_000) throw stale();
        try { hosting.requireNewWork(e.tenantId(),e.clientId(),e.agentId()); }
        catch (HostingRentApplicationException | AgentBizException denied) { throw new TeamFailure("NOT_ELIGIBLE"); }
        String route=unique(evidence).verifiedRoute(e,a.template());
        if (route==null || !route.matches("[0-9a-f]{64}")) throw new TeamFailure("NOT_ELIGIBLE");
        var existing=db.query("SELECT capability_revision,route_digest,isolated,enabled,can_recruit,quality_score,queue_depth,expires_at "
                        +"FROM agent_team_capability"+CAPABILITY+" FOR UPDATE",
                (r,i)->new Capability(r.getString(1),r.getString(2),r.getInt(3),r.getInt(4),r.getInt(5),r.getInt(6),r.getInt(7),r.getLong(8)),
                e.tenantId(),e.clientId(),e.ownerJiacn(),e.agentId(),e.bindingId(),a.template(),a.member().slot());
        if (existing.isEmpty()) {
            if (db.update("INSERT INTO agent_team_capability (tenant_id,client_id,owner_jiacn,agent_id,binding_id,template_id,slot,"
                            +"capability_revision,route_digest,isolated,can_recruit,enabled,quality_score,queue_depth,expires_at) "
                            +"VALUES (?,?,?,?,?,?,?,?,?,1,?,1,?,?,?)",e.tenantId(),e.clientId(),e.ownerJiacn(),e.agentId(),e.bindingId(),
                    a.template(),a.member().slot(),PROTOCOL,route,a.recruiter(),a.quality(),a.queue(),a.capabilityUntil())!=1) throw unavailable();
            return;
        }
        // Existing plans pin both revision and route. Renew only; never revive disabled authority.
        var c=existing.getFirst();
        if (!PROTOCOL.equals(c.revision()) || !route.equals(c.route()) || c.isolated()!=1 || c.enabled()!=1
                || c.recruiter()<0 || c.recruiter()>(a.recruiter()?1:0) || c.until()>a.capabilityUntil()) throw stale();
        if (c.recruiter()==(a.recruiter()?1:0) && c.quality()==a.quality() && c.queue()==a.queue() && c.until()==a.capabilityUntil()) return;
        if (db.update("UPDATE agent_team_capability SET can_recruit=?,quality_score=?,queue_depth=?,expires_at=?"+CAPABILITY,
                a.recruiter(),a.quality(),a.queue(),a.capabilityUntil(),e.tenantId(),e.clientId(),e.ownerJiacn(),e.agentId(),e.bindingId(),
                a.template(),a.member().slot())!=1) throw unavailable();
    }

    private List<TeamSupplyApproval> approvals(Scope owner,String agent) {
        return TeamSupplyApproval.forAgent(env.getProperty("cyf.team.supply.approvals","[]"),owner,agent);
    }
    public Map<String,Object> terms(Scope owner,String agent,String approvalId) {
        require(approvalId!=null && approvalId.matches(ID));
        lock(owner,agent);
        var a=approved(owner,agent,approvalId);
        return terms(owner,a,latest(owner,agent,a.member().bindingId(),a.template(),a.member().slot()),
                tariff(owner,a).orElseThrow(TeamFailure::unavailable));
    }
    private Map<String,Object> terms(Scope owner,TeamSupplyApproval a,Version current,int bps) {
        return a.terms(owner,bps,current.revision(),a.digest(owner,bps).equals(current.digest()));
    }
    private long currentBinding(Scope owner,String agent) {
        lock(owner,agent);
        Long binding;
        try {
            binding=identities.activeBindingsForCandidates(owner.tenantId(),owner.clientId(),owner.ownerJiacn(),Set.of(agent)).get(agent);
        } catch (AgentBizException denied) { throw missing(); }
        if (binding==null || binding<=0) throw missing();
        return binding;
    }

    // Access to posted earnings does not depend on still having a live offer or accepting new work.
    @Transactional(isolation=Isolation.READ_COMMITTED,rollbackFor=Exception.class)
    public TeamEarnings.Page earnings(Scope owner,String agent,TeamEarnings.Cursor before,int limit) {
        long binding=currentBinding(owner,agent);
        return unique(earnings).posted(new EconomyScope(owner.tenantId(),owner.clientId()),
                new TeamEarnings.Provider(owner.ownerJiacn(),agent,binding),before,limit);
    }

    public List<Map<String,Object>> list(Scope owner,String agent) {
        // A retired catalogue binding must not hide the current owner's withdrawal option.
        long binding=currentBinding(owner,agent);
        var approved=approvals(owner,agent);
        var bySlot=new HashMap<Position,TeamSupplyApproval>();
        for (var a:approved) if (a.member().bindingId()==binding) bySlot.put(new Position(a.template(),a.member().slot()),a);
        var versions=latestVersions(owner,agent,binding,POSITIONS);
        var rates=new HashMap<String,OptionalInt>();
        var result=new ArrayList<Map<String,Object>>();
        for (var position:POSITIONS) {
            var current=versions.getOrDefault(position,UNPUBLISHED);
            var a=bySlot.get(position);
            // Do not let a retired tariff hide the last withdrawable snapshot.
            var rate=a==null?OptionalInt.empty():rates.computeIfAbsent(a.feeRevision(),ignored->tariff(owner,a));
            if (rate.isPresent()) {
                var row=terms(owner,a,current,rate.getAsInt());
                result.add(row);
                if (Boolean.TRUE.equals(row.get("accepted"))) continue;
            }
            if (current.original()!=null) {
                var old=current.original();
                var row=old.approval().terms(owner,old.bps(),current.revision(),true);
                row.put("withdrawOnly",true);
                result.add(row);
            }
        }
        if (result.size()>32) throw new TeamFailure("TEAM_LIMIT");
        return List.copyOf(result);
    }

    // MONEY sequences a slot across ownership changes. Only the sequence is public to a
    // successor; attach consent exclusively for the same owner, binding and latest offer.
    private record Version(long revision,String digest,Original original) {}
    private static final Version UNPUBLISHED=new Version(0,null,null);
    private record Position(String template,String slot) {}
    private static final List<Position> POSITIONS=TeamTemplates.ALL.stream()
            .flatMap(t->t.slots().stream().map(slot->new Position(t.id(),slot))).toList();
    private static final String LATEST="""
                SELECT o.revision_no,r.approval_digest,r.approval_json,r.fee_bps,o.template_id,o.slot_id
                FROM economy_team_offer o LEFT JOIN agent_team_supply_receipt r
                  ON r.tenant_id=o.tenant_id AND r.client_id=o.client_id AND r.offer_id=o.offer_id
                  AND r.agent_id=o.agent_id AND r.template_id=o.template_id AND r.slot=o.slot_id AND r.revision_no=o.revision_no
                  AND r.owner_jiacn=o.owner_jiacn AND r.binding_id=o.binding_id AND r.owner_jiacn=? AND r.binding_id=?
                  AND r.accepted=1 AND o.accepted=1
                WHERE o.tenant_id=? AND o.client_id=? AND o.agent_id=? AND o.template_id=? AND o.slot_id=?
                ORDER BY o.revision_no DESC LIMIT 1 FOR SHARE
                """;
    private Version latest(Scope owner,String agent,long binding,String template,String slot) {
        var position=new Position(template,slot);
        return latestVersions(owner,agent,binding,List.of(position)).getOrDefault(position,UNPUBLISHED);
    }
    // One locking index seek per declared position, including retired approvals. No history scan.
    private Map<Position,Version> latestVersions(Scope owner,String agent,long binding,List<Position> positions) {
        var args=new ArrayList<>();
        for (var p:positions) Collections.addAll(args,owner.ownerJiacn(),binding,owner.tenantId(),owner.clientId(),agent,p.template(),p.slot());
        String sql=positions.size()==1?LATEST:String.join(" UNION ALL ",Collections.nCopies(positions.size(),"("+LATEST+")"));
        var rows=db.query(sql,(r,i)->{
            var position=new Position(r.getString(5),r.getString(6));
            String digest=r.getString(2);
            Original original=null;
            if (digest!=null) {
                var a=TeamSupplyApproval.parse(TeamJson.object(r.getString(3)));
                int bps=r.getInt(4);
                if (!a.member().agentId().equals(agent) || !a.member().ownerJiacn().equals(owner.ownerJiacn())
                        || a.member().bindingId()!=binding || !a.template().equals(position.template()) || !a.member().slot().equals(position.slot())
                        || !a.digest(owner,bps).equals(digest)) throw unavailable();
                original=new Original(a,bps);
            }
            return Map.entry(position,new Version(r.getLong(1),digest,original));
        },args.toArray());
        return rows.stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,Map.Entry::getValue));
    }
}
