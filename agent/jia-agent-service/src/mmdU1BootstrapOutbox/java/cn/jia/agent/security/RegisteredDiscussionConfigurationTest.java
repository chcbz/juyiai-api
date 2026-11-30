package cn.jia.agent.security;

import cn.jia.agent.service.TaskAssigneeAuthorityService;
import cn.jia.agent.skill.SkillManagementService;
import cn.jia.agent.skill.quote.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RegisteredDiscussionConfigurationTest {
    final RegisteredPricingProfiles profiles=spy(new RegisteredPricingProfiles(mock(JdbcTemplate.class),mock(SkillManagementService.class)));
    final TaskAssigneeAuthorityService.Target target=new TaskAssigneeAuthorityService.Target("t","c","provider","agent",7L,1L);
    final String h="a".repeat(64);
    CostConfigurationObservation discussion(String model) {
        return new CostConfigurationObservation("discussion","context",h,h,"TASK_DISCUSSION_TEXT_V1",
            List.of(new cn.jia.economy.pricing.CostRouteReference("MODEL_RESPONSE","INFERENCE","provider",model,"RESPONSES_TEXT_TOKENS_V1")));
    }
    MeasuredCostProfile profile(int id,CostConfigurationObservation discussion) {
        var nativeConfig=discussion("native");
        return new MeasuredCostProfile("p"+id,1,id,List.of(new MeasuredCostProfile.Slot(0,"summary","1",h,List.of(),"skill","1",h,"installed")),
            "native","context",h,h,"NATIVE_LOCAL_ARTIFACT_TEXT_V1",nativeConfig.routeRefs(),discussion);
    }
    void report(MeasuredCostProfile... entries) {
        var report=new CostProfileReport(1,List.of(entries));
        doReturn(new RegisteredPricingProfiles.Observed("agent","provider",7,"installation","host","instance",1,1,report.sha256(),CostProfileReportJson.write(report)))
            .when(profiles).atAssignment(target);
    }
    @Test void uniqueSharedPolicyComesFromOriginalAuthorizedAssignmentReportNotPricePriority() {
        var d=discussion("chat");report(profile(0,d),profile(1,d));assertEquals(d,profiles.discussionAtAssignment(target));
        verify(profiles).atAssignment(target);
        report(profile(0,d),profile(1,discussion("other")));assertNull(profiles.discussionAtAssignment(target));
        report(profile(0,d),profile(1,null));assertNull(profiles.discussionAtAssignment(target));
        report();assertNull(profiles.discussionAtAssignment(target));
    }
    @Test void absentAndCorruptReportsDoNotInventCoverage() {
        doReturn(null).when(profiles).atAssignment(target);assertNull(profiles.discussionAtAssignment(target));
        doReturn(new RegisteredPricingProfiles.Observed("agent","provider",7,"installation","host","instance",1,1,h,"{}"))
            .when(profiles).atAssignment(target);
        assertThrows(IllegalArgumentException.class,()->profiles.discussionAtAssignment(target));
    }
    @Test void registrationContentionIsRetryableNotAnAbsentDiscussionConfiguration() {
        var busy=new PreparedRuntimeEpochFence.Busy();
        doThrow(busy).when(profiles).atAssignment(target);
        assertSame(busy,assertThrows(PreparedRuntimeEpochFence.Busy.class,()->profiles.discussionAtAssignment(target)));
        var policy=discussion("chat");report(profile(0,policy));
        assertEquals(policy,profiles.discussionAtAssignment(target));
    }

}
