package cn.jia.agent.hosting;

import cn.jia.agent.service.AgentHostingWorkAdmission;
import cn.jia.economy.mapper.EconomyHostingRentMapper;
import cn.jia.economy.entity.EconomyHostingLeaseEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public final class HostingRentWorkAdmission implements AgentHostingWorkAdmission {
    private final EconomyHostingRentMapper mapper;
    private final boolean schemaEnabled;
    public HostingRentWorkAdmission(EconomyHostingRentMapper mapper,
            @Value("${economy.hosting-rent.schema-enabled:false}") boolean schemaEnabled) {
        this.mapper = mapper;
        this.schemaEnabled = schemaEnabled;
    }
    @Override
    public void requireNewWork(String tenantId, String clientId, String agentId) {
        requirePaidPeriod(lease(tenantId, clientId, agentId));
    }

    /** Preview only. No rent row locks or caller-visible lease details; admission still locks at signing. */
    public Set<String> unavailableForNewWork(String tenantId, String clientId, List<String> agents) {
        if (!schemaEnabled || agents.isEmpty()) return Set.of();
        HostingRentHttp.exact(tenantId, 50); HostingRentHttp.exact(clientId, 50);
        var denied = new HashSet<String>();
        long now = System.currentTimeMillis();
        for (int start = 0; start < agents.size(); start += 128) {
            var batch = agents.subList(start, Math.min(start + 128, agents.size()));
            for (var row : mapper.selectLatestLeasePeriods(tenantId, clientId, batch)) {
                if (denial(row, now) != null) denied.add(row.getAgentId());
            }
        }
        return Set.copyOf(denied);
    }

    /** New skill intents only. Accepted operations/recovery do not recheck rental eligibility. */
    public void requireSkillChange(String tenantId, String clientId, String agentId, String action) {
        // All new mutations stop as soon as rent expires, including enable/disable/uninstall.
        // Existing accepted commands continue through their original result/recovery paths.
        requirePaidPeriod(lease(tenantId, clientId, agentId));
    }

    /** Existing operations may finish during arrears/FINISHING. Only a committed real stop
     * fact fences subsequent activation; callers already hold the original runtime/binding roots. */
    public boolean executorStopped(String tenantId, String clientId, String agentId) {
        var current = lease(tenantId, clientId, agentId);
        return current != null && current.getExecutorStoppedAt() != null;
    }

    /** Lifecycle-only exact original relation, not a new user action or a current-owner lookup. */
    public boolean stoppedRelationship(ManagedHostingProvisioner.Preparation original) {
        var current=lease(original.tenantId(),original.clientId(),original.agentId());
        return current!=null && "FINISHING".equals(current.getStatus())
                && original.leaseId().equals(current.getLeaseId()) && original.bindingId().equals(current.getBindingId())
                && original.leaseId().equals(current.getHandoverId()) && current.getExecutorStoppedAt()!=null;
    }

    private EconomyHostingLeaseEntity lease(String tenantId, String clientId, String agentId) {
        if (!schemaEnabled) return null;
        HostingRentHttp.exact(tenantId, 50); HostingRentHttp.exact(clientId, 50); HostingRentHttp.exact(agentId, 100);
        return mapper.selectLatestLeaseForUpdate(tenantId, clientId, agentId);
    }

    private void requirePaidPeriod(EconomyHostingLeaseEntity lease) {
        String reason = denial(lease, System.currentTimeMillis());
        if (reason != null) throw new HostingRentApplicationException(409, reason);
    }

    private static final String NOT_ACTIVE = "HOSTING_RENT_NOT_ACTIVE";
    private static final String RENEWAL_REQUIRED = "HOSTING_RENT_RENEWAL_REQUIRED";

    public static boolean isPaidPeriodDenial(HostingRentApplicationException failure) {
        return failure.status() == 409 && (NOT_ACTIVE.equals(failure.code()) || RENEWAL_REQUIRED.equals(failure.code()));
    }

    private static String denial(EconomyHostingLeaseEntity lease, long now) {
        if (lease == null || "REFUNDED".equals(lease.getStatus())) return null;
        if (!"ACTIVE".equals(lease.getStatus()) || lease.getPaidThrough() == null) return NOT_ACTIVE;
        return lease.getPaidThrough() <= now ? RENEWAL_REQUIRED : null;
    }
}
