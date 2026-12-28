package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.team.TeamJson;
import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.service.AgentTaskExecutionGrantService.Scope;
import cn.jia.agent.team.TeamState.Executor;
import cn.jia.economy.task.TeamBilling.Member;
import java.math.BigInteger;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;
import static cn.jia.agent.service.impl.team.core.TeamRequests.*;

/** Closed platform declaration. Keep the exact, typed decimal strings for audit and consent. */
record TeamSupplyApproval(Map<String,Object> fields, String id, Member member, String template,
                          String feeRevision, long gross, long until, long capabilityUntil,
                          boolean recruiter, int quality, int queue) {
    static final String AGENT="agt_[0-9a-f]{32}";
    static final String ID="[A-Za-z0-9][A-Za-z0-9_-]{0,99}";
    private static final Set<String> FIELDS=Set.of("approvalId","agentId","ownerJiacn","bindingId","template","slot",
            "feeRevision","grossWen","validUntilMs","capabilityUntilMs","canRecruit","qualityScore","queueDepth");

    static List<TeamSupplyApproval> forAgent(String raw,Scope owner,String agent) {
        var found=new ArrayList<TeamSupplyApproval>();
        try {
            var rows=TeamJson.read(raw,Object[].class);
            require(rows!=null && rows.length<=1024);
            var ids=new HashSet<String>();
            var slots=new HashSet<List<String>>();
            var actors=new HashMap<String,Executor>();
            var bindings=new HashMap<Long,String>();
            for (var row:rows) {
                var a=parse(map(row));
                var m=a.member(); var actor=a.actor(owner);
                require(ids.add(a.id()) && slots.add(List.of(m.agentId(),a.template(),m.slot())));
                require(actor.equals(actors.computeIfAbsent(m.agentId(),k->actor))
                        && m.agentId().equals(bindings.computeIfAbsent(m.bindingId(),k->m.agentId())));
                if (m.agentId().equals(agent) && m.ownerJiacn().equals(owner.ownerJiacn())) found.add(a);
            }
        } catch (TeamFailure malformed) { throw unavailable(); }
        if (found.size()>32) throw new TeamFailure("TEAM_LIMIT");
        return found;
    }
    static TeamSupplyApproval parse(Map<String,Object> row) {
        require(row.keySet().equals(FIELDS));
        String id=text(row,"approvalId"), agent=text(row,"agentId"), owner=text(row,"ownerJiacn");
        String template=text(row,"template"), slot=text(row,"slot");
        long binding=decimal(row,"bindingId"), gross=decimal(row,"grossWen");
        long until=decimal(row,"validUntilMs"), capabilityUntil=decimal(row,"capabilityUntilMs");
        require(id.matches(ID) && agent.matches(AGENT) && owner.length()<=50 && !owner.equals("0")
                && binding>0 && gross>0 && until>0 && capabilityUntil>=until && capabilityUntil<Long.MAX_VALUE
                && row.get("canRecruit") instanceof Boolean
                && TeamTemplates.ALL.stream().anyMatch(t->t.id().equals(template) && t.slots().contains(slot)));
        return new TeamSupplyApproval(Map.copyOf(row),id,new Member(slot,agent,owner,binding),template,
                text(row,"feeRevision"),gross,until,capabilityUntil,(Boolean)row.get("canRecruit"),
                rank(row.get("qualityScore")),rank(row.get("queueDepth")));
    }
    private static int rank(Object value) {
        if (!(value instanceof Integer i) || i<0 || i>1_000_000) throw invalid();
        return i;
    }
    Executor actor(Scope owner) {
        return new Executor(owner.tenantId(),owner.clientId(),member.ownerJiacn(),member.agentId(),member.bindingId());
    }
    String digest(Scope owner,int bps) {
        return TeamJson.digest(List.of("team-supply-1",owner,fields,bps));
    }
    Map<String,Object> terms(Scope owner,int bps,long revision,boolean accepted) {
        long fee=BigInteger.valueOf(gross).multiply(BigInteger.valueOf(bps)).divide(BigInteger.valueOf(10000)).longValueExact();
        var result=new LinkedHashMap<>(fields);
        result.remove("ownerJiacn"); result.remove("bindingId");
        result.put("feeBps",bps); result.put("feeWen",Long.toString(fee)); result.put("netWen",Long.toString(gross-fee));
        result.put("withdrawOnly",accepted && until<=System.currentTimeMillis());
        result.put("approvalDigest",digest(owner,bps)); result.put("revision",Long.toString(revision)); result.put("accepted",accepted);
        return result;
    }
}
