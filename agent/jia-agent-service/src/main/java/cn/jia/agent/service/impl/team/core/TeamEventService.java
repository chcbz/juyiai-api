package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.service.AgentTaskEventBroker;
import cn.jia.agent.service.AgentTaskEventBroker.TaskScope;
import cn.jia.agent.team.TeamAccess;
import cn.jia.agent.team.TeamScope;
import cn.jia.core.security.FixedTenantAdmissionPolicy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.Optional;

/** Owner-only invalidations. Neither a workspace membership nor an execution grant is conferred. */
@Service
public final class TeamEventService {
    private final TeamAccess access;
    private final AgentTaskEventBroker broker;
    private final FixedTenantAdmissionPolicy admission;

    public TeamEventService(TeamAccess access, AgentTaskEventBroker broker, FixedTenantAdmissionPolicy admission) {
        this.access = access;
        this.broker = broker;
        this.admission = admission;
    }

    /** Historical teams have no signed marker and retain the existing workspace path. */
    public Optional<TeamScope> signedScope(String tenant, String client, String owner, String task) {
        TeamScope scope;
        try {
            admission.requireAdmitted(tenant, client);
            scope = new TeamScope(admission.businessTenantId(), client, owner, task);
        } catch (IllegalArgumentException outsideTeamScope) {
            return Optional.empty();
        }
        return access.marked(scope) ? Optional.of(scope) : Optional.empty();
    }

    static TaskScope channel(TeamScope s) {
        return new TaskScope(s.tenantId(), s.clientId(), s.ownerJiacn(), s.taskId());
    }

    public Flux<Long> stream(TeamScope scope, String payer, String lead, long cursor) {
        // Authorize before opening HTTP. The lead is a panel selector, never the principal.
        head(scope, payer, lead);
        var channel = channel(scope);
        var live = broker.stream(channel).filter(hint -> channel.equals(hint.scope())).map(ignored -> true);
        // Subscribe first, then read the durable head to cover T1, reconnects and the admission gap.
        // Wakeups are lossy and may also belong to C03: never use their version as a team cursor.
        return Flux.merge(live, Flux.just(true))
                .onBackpressureLatest()
                .publishOn(Schedulers.boundedElastic(), 1)
                .map(ignored -> head(scope, payer, null))
                .filter(version -> version > cursor)
                .distinctUntilChanged();
    }

    private long head(TeamScope scope, String payer, String openingLead) {
        return access.locked(scope, (root, current) -> {
            // Re-check the same owner + frozen payer for every send, including a lead replacement.
            if (!scope.equals(current.scope()) || !current.frozen().payerUserId().equals(payer)
                    || openingLead != null && !openingLead.equals(current.frozen().plan().lead().agentId())) {
                throw TeamFailure.missing();
            }
            return current.run().eventVersion();
        });
    }
}
