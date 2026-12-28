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
                    Map<String,String> accounts, Quote quote, Parent parent) {
    record Parent(long revision, String digest, String reserve) {
        static Parent of(Allocation a) { return new Parent(a.revision(),a.digest(),a.reserve()); }
    }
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
        List<?> terms = List.of(SCHEMA,"WEN",task.scope().tenantId(),
                task.scope().clientId(),task.ownerJiacn(),task.taskId(),payer,payerAccount,template,quote.quoteId(),
                quote.planDigest(),quote.feeRevision(),quote.feeBps(),quote.expiresAtMs(),quote.totalWen(),
                quote.totalFeeWen(),rows);
        // Preserve the original V2 commitment for existing and initial quotes.
        return HexFormat.of().formatHex(hash(json.writeValueAsBytes(parent==null ? terms :
                List.of(terms,parent.revision(),parent.digest(),parent.reserve()))));
    }

    static TeamSnapshot prepare(TeamStore store, Control control, ObjectMapper json, String payer, String template,
                                String plan, List<Member> members, long until, TeamSnapshot current, Allocation base) {
        id(payer);
        id(template);
        require(plan.matches("[0-9a-f]{64}"));
        members = members.stream().sorted(Comparator.comparing(Member::slot)).toList();
        TeamPrice.members(members);
        int bps = store.tariff(control);
        if (current!=null) {
            require(current.template.equals(template) && current.quote.feeRevision().equals(control.fee())
                    && current.quote.feeBps()==bps && current.quote.lines().size()==members.size());
        }
        var lines = new ArrayList<Line>();
        var accounts = new TreeMap<String,String>();
        for (int i=0;i<members.size();i++) {
            Member m = members.get(i);
            if (current!=null) {
                Line signed = current.quote.lines().get(i);
                require(m.slot().equals(signed.member().slot()));
                if (m.agentId().equals(signed.member().agentId())) {
                    require(m.equals(signed.member()));
                    lines.add(signed);
                    accounts.put(m.slot(),current.accounts.get(m.slot()));
                    continue; // No live offer or expiry check for an already signed line.
                }
            }
            var offer = store.offer(template,m,control.fee(),bps,null);
            until = Math.min(until,offer.until());
            lines.add(offer.line());
        }
        var task = store.task;
        String wallet = store.eligible("USER",payer,task.ownerJiacn(),0);
        for (Member m : members) {
            if (!accounts.containsKey(m.slot())) {
                accounts.put(m.slot(),store.eligible("AGENT",m.agentId(),m.ownerJiacn(),m.bindingId()));
            }
        }
        var price = sum(lines,bps);
        require(until > System.currentTimeMillis());
        String quoteId = "tq_team_" + UUID.randomUUID();
        Quote draft = new Quote(quoteId,plan,control.fee(),bps,until,lines,price.total(),price.fees(),null);
        Parent parent = current==null ? null : Parent.of(base);
        String digest = new TeamSnapshot(SCHEMA,task,payer,template,wallet,accounts,draft,parent).digest(json);
        Quote result = new Quote(quoteId,plan,control.fee(),bps,until,lines,price.total(),price.fees(),digest);
        return new TeamSnapshot(SCHEMA,task,payer,template,wallet,accounts,result,parent);
    }

    Quote publish(TeamStore store, ObjectMapper json) {
        long now = System.currentTimeMillis();
        require(quote.expiresAtMs()>now);
        store.write("INSERT INTO economy_task_quote(quote_id,binding_sha256,tenant_id,client_id,owner_jiacn,task_id,"
                + "payer_user_id,amount_wen,snapshot_json,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",quote.quoteId(),quote.allocationDigest(),
                store.tenant,store.client,task.ownerJiacn(),task.taskId(),payer,quote.totalWen(),json.writeValueAsString(this),now);
        return quote;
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

    void signing(TeamStore store, Control control, Set<String> inherited) {
        require(quote.feeRevision().equals(control.fee()) && quote.feeBps()==store.tariff(control));
        for (var item : quote.lines()) {
            if (inherited.contains(item.member().slot())) continue;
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

    boolean activeAccounts(TeamStore store) {
        // Same order as the ledger: ASCII agent IDs, then the payer. No provisioning or funds sufficiency test.
        var members = quote.lines().stream().map(Line::member).sorted(Comparator.comparing(Member::agentId)).toList();
        for (var m : members) {
            if (!accounts.get(m.slot()).equals(store.activeAccount("AGENT",m.agentId(),"EARNINGS",false))) return false;
        }
        return payerAccount.equals(store.activeAccount("USER",payer,"AVAILABLE",false));
    }

    /** Never trust a caller's changed-slot list, even for an ordinary quote. */
    Set<String> inheritedSlots(Allocation base, TeamSnapshot next, boolean signing) {
        require(next.parent==null || next.parent.equals(Parent.of(base)));
        Quote q = next.quote();
        require(template.equals(next.template()) && payerAccount.equals(next.payerAccount())
                && quote.feeBps()==q.feeBps() && quote.feeRevision().equals(q.feeRevision())
                && quote.lines().size()==q.lines().size() && !quote.planDigest().equals(q.planDigest()));
        var inherited = new HashSet<String>();
        for (int i=0;i<q.lines().size();i++) {
            Line a=quote.lines().get(i), b=q.lines().get(i);
            String slot=a.member().slot();
            require(slot.equals(b.member().slot()) && (!signing || a.grossWen()==b.grossWen()));
            if (a.member().agentId().equals(b.member().agentId())) {
                require(a.equals(b) && accounts.get(slot).equals(next.accounts().get(slot)));
                inherited.add(slot);
            }
        }
        require(inherited.size()<q.lines().size());
        return inherited;
    }
}
