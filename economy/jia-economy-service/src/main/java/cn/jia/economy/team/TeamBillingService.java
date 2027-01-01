package cn.jia.economy.team;

import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.exception.EconomyPostingException;
import cn.jia.economy.mapper.EconomyLedgerMapper;
import cn.jia.economy.service.EconomyPostingService;
import cn.jia.economy.task.TaskBillingException;
import cn.jia.economy.task.TaskBillingService.Task;
import cn.jia.economy.task.TeamBilling;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static cn.jia.economy.team.TeamPrice.*;
import static cn.jia.economy.team.TeamStore.*;

/** Caller owns the task, assignment/identity locks and delivery authorization. No remote calls. */
@Service
@Profile("!prod & !production")
@ConditionalOnProperty(name="economy.team.isolated-enabled",havingValue="true")
@Transactional(propagation=Propagation.MANDATORY,rollbackFor=Exception.class)
public class TeamBillingService implements TeamBilling {
    private final JdbcTemplate db;
    private final EconomyLedgerMapper ledger;
    private final EconomyPostingService posting;
    private final EconomyPreviewGate gate;
    private final ObjectMapper json;

    public TeamBillingService(JdbcTemplate jdbc, EconomyLedgerMapper ledger, EconomyPostingService posting,
                              EconomyPreviewGate gate, ObjectMapper json) {
        this.db=jdbc;
        this.ledger=ledger;
        this.posting=posting;
        this.gate=gate;
        this.json=json;
    }

    @Override @Transactional(propagation=Propagation.MANDATORY,readOnly=true)
    public Set<Member> availableOffers(Task task,String template,List<Member> members) {
        try {
            return new TeamStore(db,gate,task,true).available(template,members,false);
        } catch (TaskBillingException | EconomyPostingException denied) {
            return Set.of();
        }
    }

    @Override @Transactional(propagation=Propagation.MANDATORY,readOnly=true)
    public boolean previewAvailable(Task task,String payer,String quoteId,String plan) {
        try {
            var s = new TeamStore(db,gate,task,true);
            id(quoteId);
            id(payer);
            var control = s.control(false);
            var snap = TeamSnapshot.read(s,json,quoteId,payer);
            if (snap.parent()!=null || !snap.quote().planDigest().equals(plan)) return false;
            snap.signing(s,control,Set.of());
            snap.eligibility(s);
            return snap.activeAccounts(s) && snap.quote().expiresAtMs()>System.currentTimeMillis();
        } catch (TaskBillingException | EconomyPostingException denied) {
            return false;
        }
    }

    @Override public Set<Member> selectableOffers(Task task,String template,List<Member> members) {
        try {
            return new TeamStore(db,gate,task).available(template,members,true);
        } catch (TaskBillingException | EconomyPostingException denied) {
            return Set.of();
        }
    }

    @Override public Quote quote(Task task,String payer,String template,String plan,List<Member> members,long expiresAtMs) {
        return quoteBest(task,payer,template,List.of(new Proposal(plan,members)),expiresAtMs,Long.MAX_VALUE).orElseThrow();
    }

    @Override public Optional<Quote> quoteBest(Task task,String payer,String template,List<Proposal> proposals,
                                               long expiresAtMs,long ceilingWen) {
        var s = new TeamStore(db,gate,task);
        var control = s.control(false);
        require(!proposals.isEmpty());
        TeamSnapshot best = null;
        for (var proposal : proposals) {
            var candidate = TeamSnapshot.prepare(s,control,json,payer,template,proposal.planDigest(),proposal.members(),
                    expiresAtMs,null,null);
            long amount = candidate.quote().totalWen();
            if (amount<=ceilingWen && (best==null || amount<best.quote().totalWen())) best = candidate;
        }
        return best==null ? Optional.empty() : Optional.of(best.publish(s,json));
    }

    @Override public Quote quoteReplacement(Task task,String payer,String template,String plan,List<Member> members,
                                            long expiresAtMs,long revision,String digest) {
        var s = new TeamStore(db,gate,task);
        var control = s.control(false);
        var c = heldCharge(s,payer);
        var a = s.allocation(c);
        conflict(a.revision()==revision && a.digest().equals(digest));
        var current = signed(s,c,a);
        var next = TeamSnapshot.prepare(s,control,json,payer,template,plan,members,expiresAtMs,current,a);
        current.inheritedSlots(a,next,false);
        new TeamLedger(s,next,ledger,posting,json).lockReplacement(c,current);
        return next.publish(s,json);
    }

    // Both replacement paths: root (caller) -> shared control -> charge/allocation -> signed
    // facts -> tariff/changed offers -> eligibility -> globally sorted accounts -> escrow.
    private static Charge heldCharge(TeamStore s,String payer) {
        var c = s.lockCharge();
        conflict(c.payer().equals(payer) && State.HELD.name().equals(c.state()) && c.version()==1
                && c.reserve()!=null && c.terminal()==null);
        return c;
    }

    private TeamSnapshot signed(TeamStore s,Charge c,Allocation a) {
        var current = TeamSnapshot.read(s,json,a.quote(),c.payer());
        conflict(c.gross()==current.quote().totalWen());
        s.verifyOrigin(c,a,current);
        s.verifyLines(a,current);
        return current;
    }

    @Override public Receipt hold(Task task,String payer,String quoteId,String plan) {
        var s = new TeamStore(db,gate,task);
        var control = s.control(false);
        var snap = TeamSnapshot.read(s,json,quoteId,payer);
        require(snap.parent()==null && plan.equals(snap.quote().planDigest()));
        long now = System.currentTimeMillis();
        db.update("INSERT INTO economy_task_charge(tenant_id,client_id,owner_jiacn,task_id,quote_id,payer_user_id,"
                + "amount_wen,state,created_at,updated_at) VALUES(?,?,?,?,?,?,?,'RESERVING',?,?) ON DUPLICATE KEY UPDATE id=id",
                s.tenant,s.client,task.ownerJiacn(),task.taskId(),quoteId,payer,snap.quote().totalWen(),now,now);
        var c = s.lockCharge();
        conflict(c.original().equals(quoteId) && c.payer().equals(payer) && c.gross()==snap.quote().totalWen());
        if (!"RESERVING".equals(c.state())) {
            var a = s.allocation(c);
            conflict(a.revision()==1 && a.digest().equals(snap.quote().allocationDigest()));
            return receipt(c,a);
        }
        snap.signing(s,control,Set.of());
        String reserve = new TeamLedger(s,snap,ledger,posting,json).reserve();
        s.write("UPDATE economy_task_charge SET state='HELD',reserve_transaction_id=?,escrow_version=1,updated_at=? WHERE "
                + ROOT + " AND state='RESERVING' AND reserve_transaction_id IS NULL",reserve,now,s.tenant,s.client,
                task.ownerJiacn(),task.taskId());
        s.append(reserve,1,null,snap);
        return new Receipt(reserve,1,snap.quote().allocationDigest(),c.gross(),State.HELD,null);
    }

    @Override public Receipt reassign(Task task,String payer,long revision,String digest,String quoteId,String plan) {
        var s = new TeamStore(db,gate,task);
        var control = s.control(false);
        var c = heldCharge(s,payer);
        var a = s.allocation(c);
        var current = signed(s,c,a);
        conflict(revision>0 && digest!=null);
        if (a.revision()==Math.incrementExact(revision) && a.quote().equals(quoteId) && digest.equals(a.previous())) {
            require(plan.equals(current.quote().planDigest()));
            return receipt(c,a);
        }
        conflict(a.revision()==revision && a.digest().equals(digest));
        var next = TeamSnapshot.read(s,json,quoteId,payer);
        require(plan.equals(next.quote().planDigest()));
        next.signing(s,control,current.inheritedSlots(a,next,true));
        new TeamLedger(s,next,ledger,posting,json).lockReplacement(c,current);
        require(next.quote().expiresAtMs()>System.currentTimeMillis());
        s.append(c.reserve(),revision+1,digest,next);
        return new Receipt(c.reserve(),revision+1,next.quote().allocationDigest(),c.gross(),State.HELD,null);
    }

    @Override public Receipt captureSplit(Task task,long revision,String digest,String deliveryId,long deliveryVersion,String batch) {
        id(deliveryId);
        require(revision>0 && deliveryVersion>0 && batch.matches("[0-9a-f]{64}"));
        return close(task,revision,digest,new Delivery(deliveryId,deliveryVersion,batch));
    }

    @Override public Receipt release(Task task) { return close(task,0,null,new Delivery(null,null,null)); }

    private record Delivery(String id, Long version, String batch) {}
    private Receipt close(Task task,long revision,String digest,Delivery delivery) {
        var s = new TeamStore(db,gate,task);
        s.control(false); // stop-new and stop-dispatch never block the existing order's terminal operation
        var c = s.lockCharge();
        var a = s.allocation(c);
        boolean refund = delivery.id()==null;
        State outcome = refund ? State.RELEASED : State.CAPTURED;
        conflict(refund || (revision==a.revision() && a.digest().equals(digest)));
        if (outcome.name().equals(c.state())) {
            Delivery original = s.one("SELECT * FROM economy_team_terminal WHERE " + SCOPE
                    + " AND reserve_id=? AND revision_no=? AND allocation_digest=? AND outcome=? FOR SHARE",
                    (r,i)->new Delivery(r.getString("delivery_id"),r.getObject("delivery_version",Long.class),r.getString("batch_sha256")),
                    s.tenant,s.client,c.reserve(),a.revision(),a.digest(),outcome.name());
            conflict(Objects.equals(original,delivery) && c.terminal()!=null);
            return receipt(c,a);
        }
        conflict(State.HELD.name().equals(c.state()));
        var snap = TeamSnapshot.read(s,json,a.quote(),c.payer());
        s.verifyLines(a,snap);
        var entries = new TeamLedger(s,snap,ledger,posting,json).settle(c,a,refund,json.writeValueAsString(delivery));
        String last = entries.getLast().transactionId();
        s.write("INSERT INTO economy_team_terminal(tenant_id,client_id,reserve_id,revision_no,allocation_digest,outcome,"
                + "delivery_id,delivery_version,batch_sha256,journal_json) VALUES(?,?,?,?,?,?,?,?,?,?)",s.tenant,s.client,
                c.reserve(),a.revision(),a.digest(),outcome.name(),delivery.id(),delivery.version(),delivery.batch(),json.writeValueAsString(entries));
        s.write("UPDATE economy_task_charge SET state=?,terminal_transaction_id=?,escrow_version=?,updated_at=? WHERE "
                + ROOT + " AND state='HELD' AND reserve_transaction_id=? AND escrow_version=1",outcome.name(),last,
                c.version()+entries.size(),System.currentTimeMillis(),s.tenant,s.client,task.ownerJiacn(),task.taskId(),c.reserve());
        return new Receipt(c.reserve(),a.revision(),a.digest(),c.gross(),outcome,last);
    }

    private static Receipt receipt(Charge c,Allocation a) {
        return new Receipt(c.reserve(),a.revision(),a.digest(),c.gross(),State.valueOf(c.state()),c.terminal());
    }
}
