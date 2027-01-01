package cn.jia.agent.hosting;

import cn.jia.economy.entity.EconomyHostingLeaseEntity;
import cn.jia.economy.mapper.EconomyHostingRentMapper;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostingRentWorkAdmissionTest {
    @Test
    void historicalLocalAndRefundedAgentsAreUnaffectedButExpiredAndPendingManagedAgentsCannotStartWork() {
        var mapper = mock(EconomyHostingRentMapper.class);
        var admission = new HostingRentWorkAdmission(mapper, true);
        assertDoesNotThrow(() -> admission.requireNewWork("Tenant-A", "Client-A", "agt-test"));
        var lease = new EconomyHostingLeaseEntity().setStatus("ACTIVE").setPaidThrough(1L);
        when(mapper.selectLatestLeaseForUpdate("Tenant-A", "Client-A", "agt-test")).thenReturn(lease);
        assertEquals("HOSTING_RENT_RENEWAL_REQUIRED", assertThrows(HostingRentApplicationException.class,
                () -> admission.requireNewWork("Tenant-A", "Client-A", "agt-test")).code());
        lease.setPaidThrough(Long.MAX_VALUE);
        assertDoesNotThrow(() -> admission.requireNewWork("Tenant-A", "Client-A", "agt-test"));
        lease.setStatus("PROVISIONING").setPaidThrough(null);
        assertThrows(HostingRentApplicationException.class,
                () -> admission.requireNewWork("Tenant-A", "Client-A", "agt-test"));
        lease.setStatus("REFUNDED");
        assertDoesNotThrow(() -> admission.requireNewWork("Tenant-A", "Client-A", "agt-test"));
        verifyNoMoreInteractionsBeyondReads(mapper);
    }
    @Test void onlyKnownPeriodConflictsAreDefinitiveDenials() {
        assertFalse(HostingRentWorkAdmission.isPaidPeriodDenial(new HostingRentApplicationException(409, "UNRELATED_CONFLICT")));
        assertFalse(HostingRentWorkAdmission.isPaidPeriodDenial(new HostingRentApplicationException(503, "HOSTING_RENT_NOT_ACTIVE")));
        assertFalse(HostingRentWorkAdmission.isPaidPeriodDenial(new HostingRentApplicationException(403, "HOSTING_RENT_FORBIDDEN")));
    }

    @Test void discoveryUsesAdmissionRulesWithoutLockingEachCandidate() {
        var mapper = mock(EconomyHostingRentMapper.class);
        var admission = new HostingRentWorkAdmission(mapper, true);
        var agents = java.util.stream.IntStream.range(0,130).mapToObj(i -> "agent-" + i).toList();
        var first = agents.subList(0,128); var last = agents.subList(128,130);
        when(mapper.selectLatestLeasePeriods("tenant","client",first)).thenReturn(List.of(
                new EconomyHostingLeaseEntity().setAgentId("agent-0").setStatus("ACTIVE").setPaidThrough(1L),
                new EconomyHostingLeaseEntity().setAgentId("agent-1").setStatus("ACTIVE").setPaidThrough(Long.MAX_VALUE),
                new EconomyHostingLeaseEntity().setAgentId("agent-2").setStatus("REFUNDED"),
                new EconomyHostingLeaseEntity().setAgentId("agent-3").setStatus("ACTIVE"),
                new EconomyHostingLeaseEntity().setAgentId("agent-4").setStatus("PROVISIONING")));
        when(mapper.selectLatestLeasePeriods("tenant","client",last)).thenReturn(List.of(
                new EconomyHostingLeaseEntity().setAgentId("agent-128").setStatus("LOCKED"),
                new EconomyHostingLeaseEntity().setAgentId("agent-129").setStatus("FINISHING")));
        assertEquals(Set.of("agent-0","agent-3","agent-4","agent-128","agent-129"),
                admission.unavailableForNewWork("tenant","client",agents));
        assertTrue(admission.unavailableForNewWork("tenant","client",List.of()).isEmpty());
        verify(mapper).selectLatestLeasePeriods("tenant","client",first);
        verify(mapper).selectLatestLeasePeriods("tenant","client",last);
        verifyNoMoreInteractions(mapper);
    }

    @Test void lockedAndFinishingAreNotNewAssignmentEligibility() {
        var mapper = mock(EconomyHostingRentMapper.class);
        var admission = new HostingRentWorkAdmission(mapper, true);
        for (String status : java.util.List.of("LOCKED", "FINISHING")) {
            when(mapper.selectLatestLeaseForUpdate("tenant", "client", "agent"))
                    .thenReturn(new EconomyHostingLeaseEntity().setStatus(status).setPaidThrough(Long.MAX_VALUE));
            assertThrows(HostingRentApplicationException.class, () -> admission.requireNewWork("tenant", "client", "agent"));
        }
    }

    @Test
    void installationsWithoutHostingSchemaDoNotQueryOrMutateHistoricalAgents() {
        var mapper = mock(EconomyHostingRentMapper.class);
        var admission = new HostingRentWorkAdmission(mapper, false);
        admission.requireNewWork("Tenant-A", "Client-A", "agt-test");
        assertTrue(admission.unavailableForNewWork("Tenant-A", "Client-A", List.of("agt-test")).isEmpty());
        verifyNoInteractions(mapper);
    }
    @Test void skillMutationRulesAreCentralAndReadOnly() {
        var mapper = mock(EconomyHostingRentMapper.class);
        var admission = new HostingRentWorkAdmission(mapper, true);
        var lease = new EconomyHostingLeaseEntity().setStatus("LOCKED").setPaidThrough(Long.MAX_VALUE);
        when(mapper.selectLatestLeaseForUpdate("tenant", "client", "agent")).thenReturn(lease);
        for (String status : java.util.List.of("LOCKED", "FINISHING", "PROVISIONING")) {
            lease.setStatus(status);
            for (String action : java.util.List.of("INSTALL", "UPGRADE", "ENABLE", "DISABLE", "UNINSTALL"))
                assertThrows(HostingRentApplicationException.class,
                        () -> admission.requireSkillChange("tenant", "client", "agent", action));
        }
        lease.setStatus("ACTIVE").setPaidThrough(1L);
        for (String action : java.util.List.of("INSTALL", "UPGRADE", "ENABLE", "DISABLE", "UNINSTALL"))
            assertThrows(HostingRentApplicationException.class,
                    () -> admission.requireSkillChange("tenant", "client", "agent", action));
        lease.setPaidThrough(Long.MAX_VALUE);
        for (String action : java.util.List.of("INSTALL", "UPGRADE", "ENABLE", "DISABLE", "UNINSTALL"))
            assertDoesNotThrow(() -> admission.requireSkillChange("tenant", "client", "agent", action));
        verify(mapper, times(25)).selectLatestLeaseForUpdate("tenant", "client", "agent");
        verifyNoMoreInteractions(mapper);
    }
    @Test void absentSchemaSkipsSkillRentalQueries() {
        var mapper = mock(EconomyHostingRentMapper.class);
        var admission = new HostingRentWorkAdmission(mapper, false);
        admission.requireSkillChange("tenant", "client", "agent", "INSTALL");
        admission.requireSkillChange("tenant", "client", "agent", "UNINSTALL");
        verifyNoInteractions(mapper);
    }
    private void verifyNoMoreInteractionsBeyondReads(EconomyHostingRentMapper mapper) {
        verify(mapper, times(5)).selectLatestLeaseForUpdate("Tenant-A", "Client-A", "agt-test");
        verifyNoMoreInteractions(mapper);
    }
}
