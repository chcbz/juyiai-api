package cn.jia.agent.team.core;

import cn.jia.agent.service.impl.team.core.*;
import cn.jia.agent.team.TeamPlan;
import cn.jia.agent.team.TeamPlan.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class TeamCoreRiskTest {
    private static final Source BRIEF = new Source("brief", "file", "1", "a".repeat(64), 20);

    @Test void greyNativeAndNewOrderMustMatchTheConfiguredPartitionAndExactSeedTask() {
        var env=new org.springframework.mock.env.MockEnvironment();
        var s=new cn.jia.agent.team.TeamScope("t","client","owner","seed");
        assertTrue(TeamPolicy.isolatedScope(env,s));
        env.setActiveProfiles("grey");
        assertFalse(TeamPolicy.isolatedScope(env,s));
        env.setProperty("cyf.security.fixed-tenant.enabled","true");
        env.setProperty("cyf.security.fixed-tenant.tenant-id","t");
        env.setProperty("cyf.security.fixed-tenant.client-id","client");
        env.setProperty("cyf.team.native-isolated-enabled","true");
        env.setProperty("economy.team.isolated-enabled","true");
        env.setProperty("cyf.team.grey-task-ids","seed2,other");
        assertFalse(TeamPolicy.isolatedScope(env,s));
        env.setProperty("cyf.team.grey-task-ids","other,seed");
        assertTrue(TeamPolicy.isolatedScope(env,s));
        assertFalse(TeamPolicy.isolatedScope(env,new cn.jia.agent.team.TeamScope("t","other","owner","seed")));
        assertFalse(TeamPolicy.isolatedScope(env,new cn.jia.agent.team.TeamScope("other","client","owner","seed")));
        env.setActiveProfiles("grey","production");
        assertFalse(TeamPolicy.isolatedScope(env,s));
    }

    @Test void closedWireAndNoIdentityInjection() {
        for (String bad : List.of("{\"a\":1,\"a\":1}", "{} {}", "{\"a\":null}", "{\"a\":1.0}", "{\"a\":\"\\ud800\"}")) {
            assertThrows(TeamFailure.class, () -> TeamJson.object(bad));
        }
        assertThrows(TeamFailure.class, () -> TeamRequests.parse("REVOKE", TeamJson.object(
                "{\"mandateVersion\":\"1\",\"owner\":\"provider\"}")));
        for (String bad : List.of("01", "-1", "9223372036854775808")) {
            assertThrows(TeamFailure.class, () -> TeamRequests.parse("REVOKE", Map.of("mandateVersion", bad)));
        }
        assertThrows(TeamFailure.class, () -> TeamRequests.parse("REVOKE", Map.of("mandateVersion", 1)));
    }

    @Test void noMissingFaqOrSilentReassignment() {
        assertThrows(TeamFailure.class, () -> TeamTemplates.resolve("campaign:1", List.of("faq", "shots", "social")));
        assertThrows(TeamFailure.class, () -> TeamTemplates.resolve("unknown:1", List.of("shots", "social")));
        var template = TeamTemplates.resolve(null, List.of("faq", "shots", "social"));
        assertThrows(TeamFailure.class, () -> template.compile(Map.of("copy", "a", "story", "b"), List.of(BRIEF), 2));
        assertThrows(TeamFailure.class, () -> template.compile(Map.of("copy", "a", "story", "a", "faq", "b"), List.of(BRIEF), 2));
        var plan = template.compile(Map.of("copy", "a", "story", "b", "faq", "c"), List.of(BRIEF), 2);
        assertEquals(3, plan.participants().size());
        assertEquals(4, plan.nodes().size());
        assertEquals(2, plan.parallelism());
        assertEquals(List.of("brief"), plan.nodes().getFirst().sources());
    }

    @Test void noticeDoesNotShareRawSourcesWithFinal() {
        var template = TeamTemplates.resolve(null, List.of("basis", "notice"));
        assertThrows(TeamFailure.class, () -> template.compile(Map.of("base", "a", "change", "b"), List.of(BRIEF), 2));
        var plan = template.compile(Map.of("base", "a", "change", "b"), List.of(
                new Source("base", "first", "1", "b".repeat(64), 10),
                new Source("change", "second", "2", "c".repeat(64), 17)), 2);
        assertTrue(plan.nodes().getLast().sources().isEmpty());
        assertEquals(2, plan.nodes().getLast().upstream().size());
    }

    @Test void genericGraphAcceptsFiveButRejectsDanglingPortAndCycles() {
        var people = new ArrayList<Participant>();
        var nodes = new ArrayList<Node>();
        var inputs = new ArrayList<Edge>();
        for (int i=0; i<5; i++) {
            people.add(new Participant("slot"+i, i==0 ? "LEAD" : "MEMBER", "a"+i));
            nodes.add(new Node("draft"+i, "slot"+i, "WORK", List.of("brief"), List.of(), List.of("copy")));
            inputs.add(new Edge("draft"+i, "copy"));
        }
        nodes.add(new Node("merge", "slot0", "FINAL", List.of(), inputs, List.of("out")));
        Runnable check = () -> new TeamPlan("plan-1", "five:1", 2, people, List.of(BRIEF), nodes).validate();
        check.run();
        nodes.set(0, new Node("draft0", "slot0", "WORK", List.of(), List.of(new Edge("merge", "out")), List.of("copy")));
        assertThrows(IllegalArgumentException.class, check::run);
        nodes.set(0, new Node("draft0", "slot0", "WORK", List.of("brief"), List.of(), List.of("other")));
        assertThrows(IllegalArgumentException.class, check::run);
    }
}
