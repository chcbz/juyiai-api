package cn.jia.economy.team;

import cn.jia.economy.config.EconomyPreviewGate;
import cn.jia.economy.service.EconomyScope;
import cn.jia.economy.task.TeamBilling.Member;
import cn.jia.economy.task.TeamOfferPublication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static cn.jia.economy.team.TeamPrice.*;
import static cn.jia.economy.team.TeamSupply.*;

@Service
@Profile("grey & !prod & !production")
@ConditionalOnProperty(name="economy.team.isolated-enabled",havingValue="true")
@Transactional(propagation=Propagation.MANDATORY,rollbackFor=Exception.class)
public class TeamOfferPublicationService implements TeamOfferPublication {
    private final JdbcTemplate db;
    private final EconomyPreviewGate gate;

    public TeamOfferPublicationService(JdbcTemplate db, EconomyPreviewGate gate) {
        this.db=db;
        this.gate=gate;
    }

    private record Previous(long revision, String owner, long binding, int accepted, String fee, long gross, long until) {}

    @Override public Published append(EconomyScope scope, String template, Member member, long expectedRevision,
                                      String feeRevision, long grossWen, long validUntilMs, boolean accepted) {
        var supply = new TeamSupply(db,gate,scope,false);
        id(template);
        require(validMember(member) && expectedRevision>=0 && expectedRevision<Long.MAX_VALUE);
        // Exclusive even on the first insertion: signing takes this same scope row FOR SHARE.
        // Neither serialization nor the withdrawal fence depends on InnoDB gap locks.
        var control = supply.control(true);
        if (accepted) {
            require(control.fee().equals(feeRevision) && grossWen>0);
            supply.tariff(control);
            supply.requireEarnings(member);
        }
        var rows = db.query("SELECT * FROM economy_team_offer WHERE " + SCOPE
                + " AND template_id=? AND slot_id=? AND agent_id=? ORDER BY revision_no DESC LIMIT 1 FOR UPDATE",
                (r,i)->new Previous(r.getLong("revision_no"),r.getString("owner_jiacn"),r.getLong("binding_id"),
                        r.getInt("accepted"),r.getString("fee_revision"),r.getLong("gross_wen"),r.getLong("valid_until_ms")),
                supply.tenant,supply.client,template,member.slot(),member.agentId());
        conflict(rows.isEmpty() ? expectedRevision==0 : expectedRevision>0 && expectedRevision==rows.getFirst().revision());
        if (accepted) {
            require(validUntilMs>System.currentTimeMillis());
        } else {
            // The caller locks current identity; loss of earnings eligibility must not block withdrawal.
            conflict(!rows.isEmpty());
            var previous = rows.getFirst();
            require(previous.accepted()==1 && member.ownerJiacn().equals(previous.owner()) && member.bindingId()==previous.binding());
            feeRevision=previous.fee();
            grossWen=previous.gross();
            validUntilMs=previous.until();
        }
        var result = new Published("to_team_" + UUID.randomUUID(),Math.incrementExact(expectedRevision));
        supply.write("INSERT INTO economy_team_offer(tenant_id,client_id,offer_id,template_id,slot_id,agent_id,"
                + "owner_jiacn,binding_id,revision_no,fee_revision,gross_wen,valid_until_ms,accepted) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                supply.tenant,supply.client,result.offerId(),template,member.slot(),member.agentId(),member.ownerJiacn(),
                member.bindingId(),result.revision(),feeRevision,grossWen,validUntilMs,accepted ? 1 : 0);
        return result;
    }
}
