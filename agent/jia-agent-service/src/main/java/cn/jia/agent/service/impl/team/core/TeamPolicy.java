package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.team.*;
import cn.jia.economy.task.TeamBilling;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;

/** No synthetic fee or capability fallback. New-order policy never blocks existing reads or closure. */
@Service
public class TeamPolicy {
    public record Rules(String revision,String feeRevision,int maxMembers,int maxParallel,int searchBudget,
                        int maxChanges,int quoteSeconds,List<Integer> preferredCounts,List<String> templates,boolean recommendation) {}
    private final Environment env;
    private final ObjectProvider<TeamBilling> money;
    private final ObjectProvider<TeamPorts.Provider> parts;
    private final ObjectProvider<TeamBilling.Usage> usage;
    public TeamPolicy(Environment env,ObjectProvider<TeamBilling> money,ObjectProvider<TeamPorts.Provider> parts,ObjectProvider<TeamBilling.Usage> usage) {
        this.env=env; this.money=money; this.parts=parts; this.usage=usage;
    }
    private String get(String key) { return env.getProperty("cyf.team."+key,""); }
    public boolean dispatchEnabled() { return "true".equals(get("dispatch-enabled")); }
    public TeamBilling billing() {
        var billing=money.getIfUnique();
        if (billing==null) throw unavailable();
        return billing;
    }
    public <T> T provider(Class<T> type) {
        var present=parts.stream().filter(type::isInstance).map(type::cast).toList();
        if (present.size()!=1) throw unavailable();
        return present.getFirst();
    }
    /** Per-task gate applies to both the owner lane and native requests (whose URL carries only a run ID). */
    public static boolean isolatedScope(Environment env,TeamScope s) {
        if (env.matchesProfiles("prod", "production")) return false;
        if (!env.matchesProfiles("grey")) return true;
        return "true".equals(env.getProperty("cyf.security.fixed-tenant.enabled"))
                && s.tenantId().equals(env.getProperty("cyf.security.fixed-tenant.tenant-id"))
                && s.clientId().equals(env.getProperty("cyf.security.fixed-tenant.client-id"))
                && "true".equals(env.getProperty("cyf.team.native-isolated-enabled"))
                && "true".equals(env.getProperty("economy.team.isolated-enabled"))
                && Arrays.asList(env.getProperty("cyf.team.grey-task-ids", "").split(",",-1)).contains(s.taskId());
    }
    // Do not put the supply switch in isolatedScope: signed runs still need their native route.
    private boolean acceptingOrders() {
        return "true".equals(get("enabled")) && dispatchEnabled()
                && (!env.matchesProfiles("grey") || "true".equals(get("supply.enabled")));
    }
    private int maxChanges() { return number("max-changes",0,100); }

    /** Action hint only. Never run new-order readiness checks on a signed team's read path. */
    public boolean mayPreviewReplacement(int used) {
        if (!acceptingOrders()) return false;
        try { return used<maxChanges(); }
        catch (NumberFormatException | TeamFailure invalidLimit) { return false; }
    }
    public Rules newOrder(TeamScope s) {
        if (!isolatedScope(env,s) || !acceptingOrders()) throw unavailable();
        if (usage.getIfUnique()==null) throw unavailable();
        billing();
        var found=EnumSet.noneOf(TeamPorts.Part.class);
        for (var p:parts.stream().toList()) {
            var part=p.part();
            if (!found.add(part)) throw unavailable();
            // Leadership may change between the scheduler's readiness check and signing.
            if (!p.ready(s)) throw part==TeamPorts.Part.DISPATCH ? TeamReadinessPending.dispatch() : unavailable();
        }
        if (!found.equals(EnumSet.allOf(TeamPorts.Part.class))) throw unavailable();
        provider(TeamPorts.Chat.class); provider(TeamPorts.Dispatch.class);
        try {
            var templates=List.of(get("templates").split(",",-1));
            var preferred=Arrays.stream(get("preferred-counts").split(",",-1)).map(Integer::valueOf).toList();
            if (!TeamPlan.id(get("policy-revision")) || !TeamPlan.id(get("fee-revision"))
                    || new HashSet<>(templates).size()!=templates.size() || new HashSet<>(preferred).size()!=preferred.size()
                    || preferred.stream().anyMatch(i->i<2 || i>8)
                    || !TeamTemplates.ALL.stream().map(TeamTemplates.Template::id).toList().containsAll(templates)) throw unavailable();
            return new Rules(get("policy-revision"),get("fee-revision"),number("max-members",2,8),number("max-parallel",1,8),
                    number("search-budget",1,10000),maxChanges(),number("quote-seconds",1,3600),
                    preferred,templates,"true".equals(get("recommendation-enabled")));
        } catch (NumberFormatException malformed) { throw unavailable(); }
    }
    private int number(String key,int min,int max) {
        int n=Integer.parseInt(get(key));
        if (n<min || n>max) throw unavailable();
        return n;
    }
}
