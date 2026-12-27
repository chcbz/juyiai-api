package cn.jia.economy.team;

import cn.jia.economy.task.TaskBillingService.Task;
import cn.jia.economy.task.TeamBilling.*;
import tools.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static cn.jia.economy.team.TeamPrice.*;
import static cn.jia.economy.team.TeamStore.*;

/** Immutable, server-only quote. Wire projections never expose the account or E commitments. */
record TeamSnapshot(String schema, Task task, String payer, String template, String payerAccount,
                    Map<String,String> accounts, Quote quote) {
    private static final String SCHEMA = "TEAM_WEN_V2";
    TeamSnapshot { accounts = Map.copyOf(accounts); }

    static byte[] hash(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private String digest(ObjectMapper json) {
        // Ordered tuples, not a serialization of a mutable map. planDigest commits to authority and inputs.
        var rows = quote.lines().stream().map(l -> List.of(l.member().slot(),l.member().agentId(),
                l.member().ownerJiacn(),l.member().bindingId(),accounts.get(l.member().slot()),l.offerId(),
                l.grossWen(),l.feeWen(),l.netWen())).toList();
        return HexFormat.of().formatHex(hash(json.writeValueAsBytes(List.of(SCHEMA,"WEN",task.scope().tenantId(),
                task.scope().clientId(),task.ownerJiacn(),task.taskId(),payer,payerAccount,template,quote.quoteId(),
                quote.planDigest(),quote.feeRevision(),quote.feeBps(),quote.expiresAtMs(),quote.totalWen(),
                quote.totalFeeWen(),rows))));
    }

    static Quote publish(TeamStore store, ObjectMapper json, String payer, String template, String plan,
                         List<Member> members, long until) {
        id(payer);
        id(template);
        require(plan.matches("[0-9a-f]{64}"));
        members = members.stream().sorted(Comparator.comparing(Member::slot)).toList();
        TeamPrice.members(members);
        var control = store.control(false);
        int bps = store.tariff(control);
        var lines = new ArrayList<Line>();
        var accounts = new TreeMap<String,String>();
        for (Member m : members) {
            var offer = store.offer(template,m,control.fee(),bps,null);
            until = Math.min(until,offer.until());
            lines.add(offer.line());
            accounts.put(m.slot(),store.eligible("AGENT",m.agentId(),m.ownerJiacn(),m.bindingId()));
        }
        var task = store.task;
        String wallet = store.eligible("USER",payer,task.ownerJiacn(),0);
        var price = sum(lines,bps);
        long now = System.currentTimeMillis();
        require(until > now);
        String quoteId = "tq_team_" + UUID.randomUUID();
        Quote draft = new Quote(quoteId,plan,control.fee(),bps,until,lines,price.total(),price.fees(),null);
        String digest = new TeamSnapshot(SCHEMA,task,payer,template,wallet,accounts,draft).digest(json);
        Quote result = new Quote(quoteId,plan,control.fee(),bps,until,lines,price.total(),price.fees(),digest);
        var snapshot = new TeamSnapshot(SCHEMA,task,payer,template,wallet,accounts,result);
        store.write("INSERT INTO economy_task_quote(quote_id,binding_sha256,tenant_id,client_id,owner_jiacn,task_id,"
                + "payer_user_id,amount_wen,snapshot_json,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",quoteId,digest,
                store.tenant,store.client,task.ownerJiacn(),task.taskId(),payer,price.total(),json.writeValueAsString(snapshot),now);
        return result;
    }

    static TeamSnapshot read(TeamStore s, ObjectMapper json, String quoteId, String payer) {
        require(quoteId.startsWith("tq_team_"));
        return s.one("SELECT * FROM economy_task_quote WHERE " + ROOT + " AND quote_id=? AND payer_user_id=? FOR SHARE",
                (r,i)->{
                    var snap = json.readValue(r.getString("snapshot_json"),TeamSnapshot.class);
                    var q = snap.quote();
                    require(SCHEMA.equals(snap.schema()) && snap.task().equals(s.task) && payer.equals(snap.payer())
                            && quoteId.equals(q.quoteId()) && snap.accounts().size()==q.lines().size()
                            && q.totalWen()==r.getLong("amount_wen") && q.allocationDigest().equals(r.getString("binding_sha256"))
                            && q.allocationDigest().equals(snap.digest(json))
                            && sum(q.lines(),q.feeBps()).equals(new TeamPrice(q.totalWen(),q.totalFeeWen())));
                    return snap;
                },s.tenant,s.client,s.task.ownerJiacn(),s.task.taskId(),quoteId,payer);
    }

    void signing(TeamStore store, Control control) {
        require(quote.feeRevision().equals(control.fee()) && quote.feeBps()==store.tariff(control));
        for (var item : quote.lines()) {
            var offer = store.offer(template,item.member(),quote.feeRevision(),quote.feeBps(),item.offerId());
            require(item.equals(offer.line()) && quote.expiresAtMs()<=offer.until());
        }
        require(quote.expiresAtMs()>System.currentTimeMillis());
    }

    void eligibility(TeamStore store) {
        require(payerAccount.equals(store.eligible("USER",payer,task.ownerJiacn(),0)));
        for (Line l : quote.lines()) {
            Member m = l.member();
            require(accounts.get(m.slot()).equals(store.eligible("AGENT",m.agentId(),m.ownerJiacn(),m.bindingId())));
        }
    }

    void sameTerms(TeamSnapshot next) {
        Quote q = next.quote();
        require(template.equals(next.template()) && payerAccount.equals(next.payerAccount())
                && quote.feeBps()==q.feeBps() && quote.feeRevision().equals(q.feeRevision())
                && quote.lines().size()==q.lines().size() && !quote.planDigest().equals(q.planDigest()));
        boolean changed = false;
        for (int i=0;i<q.lines().size();i++) {
            Line a=quote.lines().get(i), b=q.lines().get(i);
            String slot=a.member().slot();
            require(slot.equals(b.member().slot()) && a.grossWen()==b.grossWen());
            if (a.member().agentId().equals(b.member().agentId())) {
                require(a.member().equals(b.member()) && accounts.get(slot).equals(next.accounts().get(slot)));
            } else changed = true;
        }
        require(changed);
    }
}
