package cn.jia.economy.team;

import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.service.EconomyScope;
import cn.jia.economy.task.TeamEarnings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;

import static cn.jia.economy.team.TeamPrice.require;

/** Posted credits, not offers, wallet expenses or a projection of a current balance. */
@Service
@Profile("!prod & !production")
@ConditionalOnProperty(name="economy.team.isolated-enabled",havingValue="true")
@Transactional(propagation=Propagation.MANDATORY,readOnly=true)
public class TeamEarningsService implements TeamEarnings {
    private final JdbcTemplate db;
    private final EconomyPreviewGate gate;

    public TeamEarningsService(JdbcTemplate db, EconomyPreviewGate gate) {
        this.db=db;
        this.gate=gate;
    }

    // Follow the beneficiary's account index through the original funding lot. The charge's
    // terminal transaction can be the platform fee; only the slot journal identifies this credit.
    private static final String CREDITS = "SELECT j.id,j.posted_at,j.status,j.signed_amount_wen" + TeamSupply.EARNINGS_JOIN + " " + """
             JOIN economy_entry j ON j.tenant_id=e.tenant_id AND j.client_id=e.client_id AND j.account_id=e.account_id
             JOIN economy_transaction p ON p.tenant_id=j.tenant_id AND p.client_id=j.client_id AND p.transaction_id=j.transaction_id
             JOIN economy_escrow b ON b.tenant_id=p.tenant_id AND b.client_id=p.client_id
                AND b.business_type='BOUNTY' AND b.business_id=p.business_id AND b.status='CAPTURED'
                AND b.currency=p.currency AND b.captured_wen=b.gross_wen AND b.refunded_wen=0
             JOIN economy_escrow_funding_lot f ON f.tenant_id=b.tenant_id AND f.client_id=b.client_id AND f.escrow_id=b.escrow_id
                AND f.currency=b.currency AND f.payer_account_id=b.payer_account_id AND f.amount_wen=b.gross_wen
             JOIN economy_team_terminal t ON t.tenant_id=f.tenant_id AND t.client_id=f.client_id
                AND t.reserve_id=f.reserve_transaction_id AND t.outcome='CAPTURED'
             JOIN economy_team_allocation alloc ON alloc.tenant_id=t.tenant_id AND alloc.client_id=t.client_id AND alloc.reserve_id=t.reserve_id
                AND alloc.revision_no=t.revision_no AND alloc.allocation_digest=t.allocation_digest AND alloc.task_id=p.business_id
             JOIN economy_task_charge c ON c.tenant_id=alloc.tenant_id AND c.client_id=alloc.client_id
                AND c.owner_jiacn=alloc.owner_jiacn AND c.task_id=alloc.task_id AND c.reserve_transaction_id=t.reserve_id AND c.state='CAPTURED'
                AND c.amount_wen=b.gross_wen AND c.escrow_version=b.version
                AND CAST(c.terminal_transaction_id AS BINARY)=JSON_UNQUOTE(JSON_EXTRACT(t.journal_json,'$[last].transactionId'))
             JOIN economy_team_line l ON l.tenant_id=t.tenant_id AND l.client_id=t.client_id
                AND l.reserve_id=t.reserve_id AND l.revision_no=t.revision_no AND l.account_id=e.account_id
                AND l.agent_id=e.owner_id AND l.owner_jiacn=e.owner_jiacn AND l.binding_id=e.binding_id
             WHERE e.tenant_id=? AND e.client_id=? AND e.owner_jiacn=? AND e.owner_id=? AND e.binding_id=?
                AND j.currency='WEN' AND j.status='POSTED' AND j.signed_amount_wen>0 AND j.signed_amount_wen=l.net_wen
                AND p.currency='WEN' AND p.status='POSTED' AND p.business_type='PAY_AGENT' AND p.credit_total_wen=l.net_wen
                AND p.debit_total_wen=l.net_wen AND p.entry_count=2
                AND EXISTS (SELECT 1 FROM economy_entry debit
                    WHERE debit.tenant_id=p.tenant_id AND debit.client_id=p.client_id AND debit.transaction_id=p.transaction_id
                    AND debit.account_id=b.escrow_account_id AND debit.signed_amount_wen=-l.net_wen
                    AND debit.currency=p.currency AND debit.status='POSTED')
                AND JSON_CONTAINS(t.journal_json,JSON_OBJECT('slot',l.slot_id,'kind','PAY_AGENT','transactionId',j.transaction_id))
                AND""" + TeamSupply.SYNTHETIC_AGENT;

    private record Row(long id, Credit credit) {}

    @Override public Page posted(EconomyScope scope, Provider provider, Cursor before, int limit) {
        var supply=new TeamSupply(db,gate,scope,true);
        require(limit>0 && limit<=100);
        supply.control("");
        var args=new ArrayList<Object>();
        Collections.addAll(args,supply.tenant,supply.client,provider.ownerJiacn(),provider.agentId(),provider.bindingId());
        String seek="";
        if (before!=null) {
            seek=" AND (j.posted_at<? OR (j.posted_at=? AND j.id<?))";
            Collections.addAll(args,before.postedAt(),before.postedAt(),before.rowId());
        }
        args.add(limit+1);
        var rows=db.query(CREDITS+seek+" ORDER BY j.posted_at DESC,j.id DESC LIMIT ?",
                (r,i)->new Row(r.getLong(1),new Credit(r.getLong(2),r.getString(3),r.getLong(4))),args.toArray());
        Cursor next=null;
        if (rows.size()>limit) {
            var last=rows.get(limit-1);
            next=new Cursor(last.credit().postedAt(),last.id());
        }
        return new Page(rows.stream().limit(limit).map(Row::credit).toList(),next);
    }
}
