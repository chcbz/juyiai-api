package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.dao.impl.team.TeamStore;
import cn.jia.agent.team.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import static cn.jia.agent.team.TeamFailure.*;

/** Durable hand-off to task. Only local, transaction joining collaborators under the root lock. */
@Service
public class TeamRecovery implements TeamWakeups {
    private final TeamStore store;
    private final TeamAuthority authority;
    private final TeamPorts.Recruitment mandates;
    private final TeamPolicy policy;
    public TeamRecovery(TeamStore store,TeamAuthority authority,TeamPorts.Recruitment mandates,TeamPolicy policy) {
        this.store=store; this.authority=authority; this.mandates=mandates; this.policy=policy;
    }
    @Override public List<Due> due(String tenant,String client,Kind kind,int limit) {
        require(TeamPlan.id(tenant) && tenant.length()<=50 && TeamPlan.id(client) && client.length()<=50
                && kind!=null && limit>0 && limit<=100);
        return store.due(tenant,client,kind,limit,System.currentTimeMillis());
    }
    @Override public Outcome process(Due hint) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw unavailable();
        var s=hint.scope();
        try {
            return authority.root(s,root->{
                long now=System.currentTimeMillis();
                if (hint.at()>now || !store.pending(hint)) return Outcome.SUPERSEDED;
                if (hint.kind()==Kind.RECRUIT) {
                    var m=store.mandate(s,hint.ref());
                    String status=TeamMandates.status(m,root);
                    if (!"ACTIVE".equals(status)) {
                        store.finish(s,m,status,"","");
                        return "EXPIRED".equals(status)?Outcome.EXPIRED:Outcome.SUPERSEDED;
                    }
                    var result=mandates.recruit(s,m.id(),m.version());
                    var signed=store.mandate(s,m.id());
                    if (!"CONSUMED".equals(signed.status()) || !signed.operationId().equals(result.get("operationId"))
                            || !signed.planId().equals(result.get("planId"))) throw unavailable();
                    return Outcome.SIGNED;
                }
                var c=authority.current(s,root); var r=c.run();
                if (!r.planId().equals(hint.ref()) || r.generation()!=hint.version() || r.initialized()
                        || !"HELD".equals(r.holdState()) || "GRANT_REVOKED".equals(r.blockedReason())) return Outcome.SUPERSEDED;
                authority.active(c);
                var lead=c.frozen().target(c.frozen().plan().lead().slot());
                String thread=policy.provider(TeamPorts.Chat.class).bind(s,r.planId(),r.generation(),r.grantId(),lead.executor());
                if (!TeamPlan.id(thread)) throw unavailable();
                authority.initialized(s,r.planId(),r.generation(),r.grantId(),thread);
                return Outcome.INITIALIZED;
            });
        } catch (RuntimeException rejected) {
            // A failed transaction (including an unknown commit result) is over. Only defer an
            // unchanged pending hint. Never substitute a new authorization, key, or price.
            authority.root(s,root->{
                if (store.pending(hint)) {
                    long now=System.currentTimeMillis();
                    long next=hint.kind()==Kind.RECRUIT
                            ? nextRecruit(now,store.mandate(s,hint.ref()).expiresAt(),rejected) : now+30000;
                    if (next>hint.at()) store.defer(hint,next);
                }
                return null;
            });
            throw rejected;
        }
    }
    private static long nextRecruit(long now,long deadline,RuntimeException rejected) {
        if (rejected instanceof TeamReadinessPending) {
            // Allow dispatch or runtime to recover before a short mandate expires.
            return Math.min(deadline,now+Math.clamp((deadline-now)/2,1000L,30000L));
        }
        if (rejected instanceof TeamFailure f && f.status()!=503
                || rejected instanceof cn.jia.economy.task.TaskBillingException
                || rejected instanceof cn.jia.economy.exception.EconomyPostingException)
            return deadline; // requires owner action or expiry
        return Math.min(deadline,now+30000);
    }
}
