package cn.jia.agent.team;

import java.util.*;

/** The public graph is not an authority. Production plans must also match a registered template. */
public record TeamPlan(String schema, String template, int parallelism, List<Participant> participants,
                       List<Source> sources, List<Node> nodes) {
    public TeamPlan {
        participants = List.copyOf(participants);
        sources = List.copyOf(sources);
        nodes = List.copyOf(nodes);
    }
    public record Participant(String slot, String role, String agentId) {}
    public record Source(String slot, String fileId, String version, String sha256, int byteLength) {}
    public record Edge(String nodeId, String port) {}
    public record Node(String nodeId, String slot, String kind, List<String> sources,
                       List<Edge> upstream, List<String> outputs) {
        public Node {
            sources = List.copyOf(sources);
            upstream = List.copyOf(upstream);
            outputs = List.copyOf(outputs);
        }
    }
    public Participant lead() {
        return participants.stream().filter(p -> "LEAD".equals(p.role())).findFirst().orElseThrow();
    }
    public Node node(String id) {
        return nodes.stream().filter(n -> n.nodeId().equals(id)).findFirst().orElseThrow();
    }
    public void validate() {
        require("plan-1".equals(schema) && template.matches("[a-z][a-z0-9_-]{0,39}:[1-9][0-9]{0,8}"));
        require(parallelism >= 1 && parallelism <= 8 && participants.size() >= 2 && participants.size() <= 8);
        require(nodes.size() >= 2 && nodes.size() <= 24 && !sources.isEmpty() && sources.size() <= 16);
        Set<String> agents = new HashSet<>(), slots = new HashSet<>(), files = new HashSet<>(), labels = new HashSet<>();
        for (var p : participants) {
            require(key(p.slot()) && slots.add(p.slot()) && Set.of("LEAD", "MEMBER").contains(p.role()));
            require(id(p.agentId()) && agents.add(p.agentId()));
        }
        require(participants.stream().filter(p -> "LEAD".equals(p.role())).count() == 1);
        for (var s : sources) {
            require(key(s.slot()) && labels.add(s.slot()) && id(s.fileId()) && files.add(s.fileId()));
            require(s.version().matches("0|[1-9][0-9]{0,18}") && Long.parseLong(s.version()) >= 0);
            require(s.sha256().matches("[0-9a-f]{64}") && s.byteLength() >= 1 && s.byteLength() <= 32768);
        }
        Map<String, Node> graph = new HashMap<>();
        Set<String> assigned = new HashSet<>(), used = new HashSet<>();
        Node sink = null;
        for (var n : nodes) {
            require(key(n.nodeId()) && graph.put(n.nodeId(), n) == null && slots.contains(n.slot()));
            assigned.add(n.slot());
            require(labels.containsAll(n.sources()) && distinct(n.sources(), 16));
            used.addAll(n.sources());
            require(distinct(n.upstream(), 184) && (!n.upstream().isEmpty() || !n.sources().isEmpty()));
            require(distinct(n.outputs(), 8) && !n.outputs().isEmpty() && n.outputs().stream().allMatch(TeamPlan::key));
            if ("FINAL".equals(n.kind())) {
                require(sink == null && n.slot().equals(lead().slot()));
                sink = n;
            } else require("WORK".equals(n.kind()));
        }
        require(sink != null && used.equals(labels) && slots.equals(assigned));
        Map<String, Integer> depths = new HashMap<>();
        depth(graph, sink, depths);
        // Traversing backwards from the only sink rejects both orphans and disconnected cycles.
        require(depths.size() == graph.size());
    }
    private static int depth(Map<String, Node> graph, Node n, Map<String, Integer> depths) {
        Integer known = depths.putIfAbsent(n.nodeId(), 0);
        if (known != null) { require(known > 0); return known; }
        int depth = 1;
        for (var edge : n.upstream()) {
            var producer = graph.get(edge.nodeId());
            require(producer != null && producer.outputs().contains(edge.port()));
            depth = Math.max(depth, depth(graph, producer, depths) + 1);
        }
        require(depth <= 8);
        depths.put(n.nodeId(), depth);
        return depth;
    }
    private static boolean distinct(List<?> values, int limit) {
        return values.size() <= limit && new HashSet<>(values).size() == values.size();
    }
    private static boolean key(String value) { return value.matches("[a-z][a-z0-9_-]{0,39}"); }
    public static boolean id(String value) {
        return value != null && !value.isBlank() && value.equals(value.strip()) && value.codePointCount(0, value.length()) <= 100
                && value.codePoints().noneMatch(c -> Character.isISOControl(c) || c >= 0xd800 && c <= 0xdfff);
    }
    private static void require(boolean ok) { if (!ok) throw new IllegalArgumentException("Invalid team graph"); }
}
