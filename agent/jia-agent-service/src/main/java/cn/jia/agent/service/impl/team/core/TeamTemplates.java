package cn.jia.agent.service.impl.team.core;

import cn.jia.agent.team.TeamFailure;
import cn.jia.agent.team.TeamPlan;
import cn.jia.agent.team.TeamPlan.*;
import java.util.*;
import static cn.jia.agent.team.TeamFailure.*;

/** Versioned, server-owned declarations. No graph/role/script is accepted from the wire. */
public final class TeamTemplates {
    private TeamTemplates() {}
    public record Draft(String node, String slot, String port, List<String> inputs, List<String> affects) {}
    public record Template(String id, String lead, List<String> goals, List<String> required, List<String> optional,
                           List<String> finalInputs, List<Draft> drafts) {
        public List<String> slots() { return drafts.stream().map(Draft::slot).sorted().toList(); }
        public List<String> sourceSlots() {
            return java.util.stream.Stream.concat(required.stream(), optional.stream()).sorted().toList();
        }
        public List<String> impact(String nodeId) {
            if ("merge".equals(nodeId)) return goals;
            return drafts.stream().filter(d -> d.node().equals(nodeId)).map(Draft::affects).findFirst().orElseThrow(TeamFailure::invalid);
        }
        public TeamPlan compile(Map<String, String> assignments, List<Source> files, int maxParallel) {
            var names = files.stream().map(Source::slot).toList();
            require(names.containsAll(required) && sourceSlots().containsAll(names));
            require(assignments.keySet().equals(Set.copyOf(slots())));
            var people = slots().stream().map(s -> new Participant(s, s.equals(lead) ? "LEAD" : "MEMBER", assignments.get(s))).toList();
            List<Node> nodes = new ArrayList<>();
            List<Edge> upstream = new ArrayList<>();
            for (var d : drafts) {
                nodes.add(new Node(d.node(), d.slot(), "WORK", d.inputs().stream().filter(names::contains).sorted().toList(),
                        List.of(), List.of(d.port())));
                upstream.add(new Edge(d.node(), d.port()));
            }
            upstream.sort(Comparator.comparing(Edge::nodeId).thenComparing(Edge::port));
            nodes.add(new Node("merge", lead, "FINAL", finalInputs.stream().filter(names::contains).sorted().toList(), upstream, goals));
            nodes.sort(Comparator.comparing(Node::nodeId));
            var plan = new TeamPlan("plan-1", id, Math.min(maxParallel, people.size()), people,
                    files.stream().sorted(Comparator.comparing(Source::slot)).toList(), nodes);
            try { plan.validate(); } catch (IllegalArgumentException invalidGraph) { throw invalid(); }
            return plan;
        }
    }
    private static final List<String> NOTICE = List.of("basis", "notice");
    private static final List<String> BRIEF = List.of("brand", "brief");
    private static final Draft COPY = new Draft("social", "copy", "draft", BRIEF, List.of("social"));
    private static final Draft STORY = new Draft("shots", "story", "timeline", BRIEF, List.of("shots"));
    private static final Draft FAQ = new Draft("questions", "faq", "answers", BRIEF, List.of("faq"));
    public static final List<Template> ALL = List.of(
            new Template("notice:1", "base", NOTICE, List.of("base", "change"), List.of(), List.of(), List.of(
                    new Draft("base", "base", "card", List.of("base"), NOTICE),
                    new Draft("change", "change", "card", List.of("change"), NOTICE))),
            new Template("campaign:1", "copy", List.of("shots", "social"), List.of("brief"), List.of("brand"), BRIEF, List.of(COPY, STORY)),
            new Template("campaign-trio:1", "copy", List.of("faq", "shots", "social"), List.of("brief"), List.of("brand"), BRIEF, List.of(COPY, STORY, FAQ)));
    public static Template resolve(String id, List<String> goals) {
        var sorted = goals.stream().sorted().toList();
        return ALL.stream().filter(t -> (id == null || id.equals(t.id())) && t.goals().equals(sorted))
                .findFirst().orElseThrow(TeamFailure::invalid);
    }
}
