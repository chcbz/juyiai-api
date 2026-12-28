package cn.jia.economy.team;

import cn.jia.economy.common.*;
import cn.jia.economy.entity.EconomyAccountEntity;
import cn.jia.economy.mapper.EconomyLedgerMapper;
import cn.jia.economy.service.*;
import cn.jia.economy.task.TeamBilling.Line;
import tools.jackson.databind.ObjectMapper;
import java.util.*;

import static cn.jia.economy.common.EconomyAccountOwnerType.*;
import static cn.jia.economy.common.EconomyAccountPurpose.*;
import static cn.jia.economy.common.EconomyJournalType.*;
import static cn.jia.economy.team.TeamStore.*;

/** Uses the same account keys, escrow and nested REQUIRED postings as a funded bounty. */
final class TeamLedger {
    private final EconomyLedgerMapper ledger;
    private final EconomyPostingService posting;
    private final ObjectMapper json;
    private final TeamStore s;
    private final TeamSnapshot snap;
    private final EconomyAccountKey wallet, escrow;
    private static final EconomyAccountKey FEE = new EconomyAccountKey("WEN",SYSTEM,"PLATFORM_FEE",PLATFORM_FEE);

    TeamLedger(TeamStore store, TeamSnapshot snap, EconomyLedgerMapper ledger, EconomyPostingService posting, ObjectMapper json) {
        this.s = store;
        this.snap = snap;
        this.ledger = ledger;
        this.posting = posting;
        this.json = json;
        wallet = new EconomyAccountKey("WEN",USER,snap.payer(),AVAILABLE);
        escrow = new EconomyAccountKey("WEN",TASK,s.task.taskId(),ESCROW);
    }

    private static EconomyAccountKey earnings(Line line) {
        return new EconomyAccountKey("WEN",AGENT,line.member().agentId(),EARNINGS);
    }

    private EconomyAccountEntity lock(EconomyAccountKey k) {
        var row = ledger.selectAccountForUpdate(s.tenant,s.client,"WEN",k.ownerType().name(),k.ownerId(),k.purpose().name());
        conflict(row!=null && "ACTIVE".equals(row.getStatus()) && Integer.valueOf(0).equals(row.getAllowNegative())
                && row.getBalanceWen()>=0 && k.ownerId().equals(row.getOwnerId()));
        return row;
    }

    private void provision(EconomyAccountKey k) {
        long now = System.currentTimeMillis();
        String id = "team_" + HexFormat.of().formatHex(TeamSnapshot.hash(json.writeValueAsBytes(
                List.of(s.tenant,s.client,k.ownerType().name(),k.ownerId(),k.purpose().name()))));
        ledger.insertAccountIfAbsentAndLock(new EconomyAccountEntity().setTenantId(s.tenant).setClientId(s.client)
                .setAccountId(id).setCurrency("WEN").setOwnerType(k.ownerType().name()).setOwnerId(k.ownerId())
                .setPurpose(k.purpose().name()).setStatus("ACTIVE").setAllowNegative(0).setBalanceWen(0L)
                .setVersion(0L).setCreateTime(now).setUpdateTime(now));
    }

    void lockReplacement(Charge held, TeamSnapshot signed) {
        // One global lock pass for the proposed recipients. The escrow backs the signed
        // amount, not a potentially higher/lower preview. Never provision on this path.
        lockAccounts(held,false,signed);
    }

    /** All recipients are locked before the escrow root, never per payee. Refund deliberately
     * does not require a live agent or a still-open supply/eligibility record. */
    private void lockAccounts(Charge held, boolean refund, TeamSnapshot replacementBase) {
        var signed = replacementBase==null ? snap : replacementBase;
        var keys = new TreeMap<EconomyAccountKey,String>(EconomyAccountKey.LOCK_ORDER);
        keys.put(wallet,snap.payerAccount());
        keys.put(escrow,null);
        if (!refund) {
            snap.eligibility(s);
            for (var l : snap.quote().lines()) keys.put(earnings(l),snap.accounts().get(l.member().slot()));
            if (signed.quote().totalFeeWen()>0) keys.put(FEE,null);
        }
        EconomyAccountEntity account = null;
        for (var entry : keys.entrySet()) {
            var k = entry.getKey();
            if ((k.equals(FEE) && replacementBase==null) || (k.equals(escrow) && held==null)) provision(k);
            var row = lock(k);
            conflict(entry.getValue()==null || row.getAccountId().equals(entry.getValue()));
            if (k.equals(escrow)) account = row;
        }
        conflict(account!=null && account.getBalanceWen()==(held==null ? 0L : held.gross()));
        if (held!=null) {
            var root = ledger.selectEscrowByBusinessForUpdate(s.tenant,s.client,"BOUNTY",s.task.taskId());
            var lot = ledger.selectFundingLotByTransaction(s.tenant,s.client,held.reserve());
            conflict(root!=null && lot!=null && "ACTIVE".equals(root.getStatus()) && root.getVersion()==1L
                    && held.version()==1 && held.gross()==signed.quote().totalWen() && root.getGrossWen()==held.gross()
                    && root.getCapturedWen()==0 && root.getRefundedWen()==0 && lot.getAmountWen()==held.gross()
                    && account.getAccountId().equals(root.getEscrowAccountId()) && root.getEscrowId().equals(lot.getEscrowId())
                    && snap.payerAccount().equals(root.getPayerAccountId()) && snap.payerAccount().equals(lot.getPayerAccountId()));
        }
    }

    private EconomyPostingResult post(String reserve, long revision, String slot, EconomyJournalType kind,
                                      EconomyAccountKey destination, long amount, long version, String delivery) {
        boolean funding = kind==RESERVE_BOUNTY;
        var debit = funding ? wallet : escrow;
        byte[] key = json.writeValueAsBytes(List.of("team-ledger-v2",s.tenant,s.client,s.task.ownerJiacn(),s.task.taskId(),
                reserve,revision,kind.name(),slot));
        byte[] request = TeamSnapshot.hash(json.writeValueAsBytes(List.of(HexFormat.of().formatHex(key),
                snap.quote().allocationDigest(),destination.ownerId(),amount,version,delivery)));
        var result = posting.post(new EconomyPostingCommand(s.task.scope(),new EconomyPrincipal(EconomyPrincipalType.USER,snap.payer()),
                UUID.nameUUIDFromBytes(key).toString(),request,kind,s.task.taskId(),
                List.of(new EconomyPostingLine(debit,-amount),new EconomyPostingLine(destination,amount)),
                funding ? new EconomyEscrowFunding(EconomyEscrowType.BOUNTY,wallet,escrow,amount,null) : null,
                funding ? null : new EconomyEscrowSettlement(EconomyEscrowType.BOUNTY,escrow,destination,amount,version,reserve)));
        conflict("POSTED".equals(result.status()) && result.debitTotalWen()==amount && result.creditTotalWen()==amount);
        return result;
    }

    String reserve() {
        lockAccounts(null,false,null);
        TeamPrice.require(snap.quote().expiresAtMs()>System.currentTimeMillis());
        var result = post(snap.quote().quoteId(),1,"",RESERVE_BOUNTY,escrow,snap.quote().totalWen(),0,"");
        conflict(result.escrow()!=null && result.escrow().escrowVersion()==1
                && result.escrow().fundingAmountWen()==snap.quote().totalWen());
        return result.transactionId();
    }

    record Entry(String slot, String kind, String transactionId) {}
    List<Entry> settle(Charge c, Allocation a, boolean refund, String delivery) {
        lockAccounts(c,refund,null);
        var entries = new ArrayList<Entry>();
        long version = c.version();
        if (refund) {
            var result = post(c.reserve(),a.revision(),"",REFUND_BOUNTY,wallet,c.gross(),version++,delivery);
            entries.add(new Entry("",REFUND_BOUNTY.name(),result.transactionId()));
        } else {
            for (Line l : snap.quote().lines()) {
                var result = post(c.reserve(),a.revision(),l.member().slot(),PAY_AGENT,earnings(l),l.netWen(),version++,delivery);
                entries.add(new Entry(l.member().slot(),PAY_AGENT.name(),result.transactionId()));
            }
            if (snap.quote().totalFeeWen()>0) {
                var result = post(c.reserve(),a.revision(),"",CAPTURE_FEE,FEE,snap.quote().totalFeeWen(),version++,delivery);
                entries.add(new Entry("",CAPTURE_FEE.name(),result.transactionId()));
            }
        }
        var root = ledger.selectEscrowByBusinessForUpdate(s.tenant,s.client,"BOUNTY",s.task.taskId());
        conflict(root.getVersion()==version && (refund ? "REFUNDED" : "CAPTURED").equals(root.getStatus())
                && root.getCapturedWen()==(refund ? 0L : c.gross()) && root.getRefundedWen()==(refund ? c.gross() : 0L)
                && lock(escrow).getBalanceWen()==0);
        return entries;
    }
}
