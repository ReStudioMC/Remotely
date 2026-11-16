package redxax.oxy.remotely.flow.ui;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

final class GraphLayout {
    private static final int COLUMN_GAP = 40;
    private static final int ROW_GAP = 32;
    private static final int ALIGN_GAP = 16;
    private static final int ALIGN_DISTANCE = ROW_GAP * 3;

    record Node(String id, int width, int height, boolean execution, int anchor) {
    }

    record Edge(String source, String target, boolean flow, double sourceOrder, double targetOrder,
                double sourceX, double targetX) {
    }

    record Position(int x, int y) {
    }

    private record Track(int branch, int row) {
    }

    private record Visit(String id, int branch) {
    }

    static Map<String, Position> arrange(List<Node> nodes, List<Edge> edges, int x, int y, int wireOffset) {
        Map<String, Node> byId = new LinkedHashMap<>();
        Map<String, Integer> order = new HashMap<>();
        Map<String, List<Edge>> incoming = new HashMap<>();
        Map<String, List<Edge>> outgoing = new HashMap<>();
        for (Node node : nodes) {
            order.put(node.id(), byId.size());
            byId.put(node.id(), node);
            incoming.put(node.id(), new ArrayList<>());
            outgoing.put(node.id(), new ArrayList<>());
        }
        for (Edge edge : edges) {
            if (byId.containsKey(edge.source()) && byId.containsKey(edge.target()) && !edge.source().equals(edge.target())) {
                outgoing.get(edge.source()).add(edge);
                incoming.get(edge.target()).add(edge);
            }
        }
        Comparator<Edge> edgeOrder = Comparator.comparing((Edge edge) -> !edge.flow())
            .thenComparingDouble(Edge::sourceOrder)
            .thenComparingDouble(Edge::targetOrder)
            .thenComparingInt(edge -> order.get(edge.target()));
        outgoing.values().forEach(list -> list.sort(edgeOrder));

        Map<String, Position> positions = new LinkedHashMap<>();
        Set<String> remaining = new LinkedHashSet<>(byId.keySet());
        while (!remaining.isEmpty()) {
            Set<String> component = new LinkedHashSet<>();
            ArrayDeque<String> pending = new ArrayDeque<>();
            pending.add(remaining.iterator().next());
            while (!pending.isEmpty()) {
                String id = pending.removeFirst();
                if (!remaining.remove(id)) {
                    continue;
                }
                component.add(id);
                outgoing.get(id).forEach(edge -> pending.addLast(edge.target()));
                incoming.get(id).forEach(edge -> pending.addLast(edge.source()));
            }
            List<String> sorted = component.stream().sorted(Comparator.comparingInt(order::get)).toList();
            y = arrangeComponent(sorted, byId, incoming, outgoing, order, positions, x, y, wireOffset) + ROW_GAP * 2;
        }
        return positions;
    }

    private static int arrangeComponent(List<String> nodes, Map<String, Node> byId,
                                        Map<String, List<Edge>> incoming, Map<String, List<Edge>> outgoing,
                                        Map<String, Integer> order, Map<String, Position> positions, int x, int y, int wireOffset) {
        Map<String, Integer> counts = new HashMap<>();
        PriorityQueue<String> ready = new PriorityQueue<>(Comparator.comparingInt(order::get));
        Set<String> remaining = new LinkedHashSet<>(nodes);
        for (String id : nodes) {
            int count = incoming.get(id).size();
            counts.put(id, count);
            if (count == 0) {
                ready.add(id);
            }
        }
        List<String> sorted = new ArrayList<>();
        while (!remaining.isEmpty()) {
            String id = ready.isEmpty() ? remaining.iterator().next() : ready.remove();
            if (!remaining.remove(id)) {
                continue;
            }
            sorted.add(id);
            for (Edge edge : outgoing.get(id)) {
                if (remaining.contains(edge.target()) && counts.merge(edge.target(), -1, Integer::sum) == 0) {
                    ready.add(edge.target());
                }
            }
        }

        Map<String, Integer> sequence = new HashMap<>();
        Map<String, Integer> columns = new HashMap<>();
        for (String id : sorted) {
            sequence.put(id, sequence.size());
            int column = 0;
            for (Edge edge : incoming.get(id)) {
                if (sequence.containsKey(edge.source()) && (!byId.get(id).execution() || edge.flow())) {
                    column = Math.max(column, columns.get(edge.source()) + 1);
                }
            }
            columns.put(id, column);
        }
        Map<String, List<Edge>> forward = new HashMap<>();
        for (String id : sorted) {
            forward.put(id, outgoing.get(id).stream()
                .filter(edge -> sequence.get(edge.source()) < sequence.get(edge.target())).toList());
        }
        for (int index = sorted.size() - 1; index >= 0; index--) {
            String id = sorted.get(index);
            if (!byId.get(id).execution() && !forward.get(id).isEmpty()) {
                int consumer = forward.get(id).stream().mapToInt(edge -> columns.get(edge.target())).min().orElseThrow();
                int source = incoming.get(id).stream().filter(edge -> byId.get(edge.source()).execution())
                    .mapToInt(edge -> columns.get(edge.source()) + 1).max().orElse(consumer - 1);
                columns.put(id, Math.max(consumer - 1, Math.min(consumer, source)));
            }
        }

        Map<String, Integer> branches = new HashMap<>();
        int branchCount = 0;
        for (String root : sorted) {
            if (!byId.get(root).execution() || branches.containsKey(root)) {
                continue;
            }
            ArrayDeque<Visit> pending = new ArrayDeque<>();
            pending.push(new Visit(root, branchCount++));
            while (!pending.isEmpty()) {
                Visit visit = pending.pop();
                if (branches.containsKey(visit.id())) {
                    continue;
                }
                int branch = visit.branch() < 0 ? branchCount++ : visit.branch();
                branches.put(visit.id(), branch);
                List<Edge> flow = forward.get(visit.id()).stream().filter(Edge::flow).toList();
                for (int index = flow.size() - 1; index >= 0; index--) {
                    pending.push(new Visit(flow.get(index).target(), index == 0 ? branch : -1));
                }
            }
        }

        Map<String, Track> tracks = new HashMap<>();
        Map<Track, Set<Integer>> occupied = new HashMap<>();
        for (String id : sorted) {
            if (byId.get(id).execution()) {
                Track track = new Track(branches.get(id), 0);
                tracks.put(id, track);
                occupied.computeIfAbsent(track, ignored -> new HashSet<>()).add(columns.get(id));
            }
        }
        List<String> dependencies = sorted.stream().filter(id -> !byId.get(id).execution())
            .sorted(Comparator.comparingInt((String id) -> columns.get(id)).reversed()
                .thenComparing(Comparator.comparingInt((String id) -> sequence.get(id)).reversed())
                .thenComparingDouble(id -> forward.get(id).stream().mapToDouble(Edge::targetOrder).min().orElse(0))
                .thenComparingInt(order::get)).toList();
        for (String id : dependencies) {
            Edge consumer = forward.get(id).stream().min(Comparator
                .comparingInt((Edge edge) -> columns.get(edge.target()))
                .thenComparingDouble(Edge::targetOrder)
                .thenComparingInt(edge -> order.get(edge.target()))).orElse(null);
            Track parent = consumer != null ? tracks.get(consumer.target()) : null;
            int branch = parent != null ? parent.branch() : 0;
            int row = parent != null ? parent.row() + (byId.get(consumer.target()).execution() ? 1 : 0)
                : branchCount > 0 ? 1 : 0;
            Track track = new Track(branch, row);
            while (occupied.getOrDefault(track, Set.of()).contains(columns.get(id))) {
                track = new Track(branch, ++row);
            }
            tracks.put(id, track);
            occupied.computeIfAbsent(track, ignored -> new HashSet<>()).add(columns.get(id));
        }

        Map<Integer, Integer> widths = new HashMap<>();
        Map<Track, List<String>> rows = new HashMap<>();
        for (String id : sorted) {
            widths.merge(columns.get(id), byId.get(id).width(), Math::max);
            rows.computeIfAbsent(tracks.get(id), ignored -> new ArrayList<>()).add(id);
        }
        Map<Integer, Integer> gaps = new HashMap<>();
        Set<Integer> uneven = new HashSet<>();
        for (String id : sorted) {
            int column = columns.get(id);
            for (Edge edge : forward.get(id)) {
                if (columns.get(edge.target()) != column + 1 || edge.sourceX() <= 0 || edge.targetX() <= 0) {
                    continue;
                }
                int gap = (int) Math.round(edge.sourceX() - edge.targetX() + wireOffset * 2) - widths.get(column);
                Integer previous = gaps.putIfAbsent(column, gap);
                if (gap < ALIGN_GAP || gap > COLUMN_GAP || previous != null && previous != gap) {
                    uneven.add(column);
                }
            }
        }
        Map<Integer, Integer> columnX = new HashMap<>();
        int cursor = x;
        for (int column : widths.keySet().stream().sorted().toList()) {
            columnX.put(column, cursor);
            cursor += widths.get(column) + (uneven.contains(column) ? COLUMN_GAP : gaps.getOrDefault(column, COLUMN_GAP));
        }
        List<Track> rowOrder = rows.keySet().stream().sorted(Comparator.comparingInt(Track::branch)
            .thenComparingInt(Track::row)).toList();
        Map<Integer, Integer> bottoms = new HashMap<>();
        Map<Integer, String> lastInColumn = new HashMap<>();
        Map<String, String> above = new HashMap<>();
        Map<String, String> below = new HashMap<>();
        int baseline = y - ROW_GAP;
        for (Track track : rowOrder) {
            baseline += ROW_GAP;
            for (String id : rows.get(track)) {
                Node node = byId.get(id);
                baseline = Math.max(baseline, y + node.anchor());
                Integer previousBottom = bottoms.get(columns.get(id));
                if (previousBottom != null) {
                    baseline = Math.max(baseline, previousBottom + ROW_GAP + node.anchor());
                }
                if (!node.execution()) {
                    for (Edge edge : forward.get(id)) {
                        Position consumer = positions.get(edge.target());
                        if (byId.get(edge.target()).execution() && consumer != null) {
                            baseline = Math.max(baseline, consumer.y() + byId.get(edge.target()).height() + ROW_GAP);
                        }
                    }
                }
            }
            for (String id : rows.get(track)) {
                Node node = byId.get(id);
                Position position = new Position(columnX.get(columns.get(id)), baseline - node.anchor());
                positions.put(id, position);
                String previous = lastInColumn.put(columns.get(id), id);
                if (previous != null) {
                    above.put(id, previous);
                    below.put(previous, id);
                }
                int nodeBottom = position.y() + node.height();
                bottoms.put(columns.get(id), nodeBottom);
            }
        }
        for (String id : sorted) {
            if (byId.get(id).execution()) {
                List<Edge> flow = incoming.get(id).stream()
                    .filter(edge -> edge.flow() && sequence.get(edge.source()) < sequence.get(id)).toList();
                alignNode(id, flow, byId, positions, above, below, y);
            }
        }
        for (String id : dependencies) {
            List<Edge> connections = new ArrayList<>(forward.get(id));
            incoming.get(id).stream().filter(edge -> sequence.get(edge.source()) < sequence.get(id)).forEach(connections::add);
            alignNode(id, connections, byId, positions, above, below, y);
        }
        int bottom = y;
        for (String id : sorted) {
            bottom = Math.max(bottom, positions.get(id).y() + byId.get(id).height());
        }
        return bottom;
    }

    private static void alignNode(String id, List<Edge> edges, Map<String, Node> nodes,
                                  Map<String, Position> positions, Map<String, String> above,
                                  Map<String, String> below, int top) {
        Node node = nodes.get(id);
        Position current = positions.get(id);
        String previous = above.get(id);
        String next = below.get(id);
        int minY = previous != null ? positions.get(previous).y() + nodes.get(previous).height() + ALIGN_GAP : top;
        int maxY = next != null ? positions.get(next).y() - node.height() - ALIGN_GAP : Integer.MAX_VALUE;
        int bestY = current.y();
        int distance = node.execution() ? ALIGN_DISTANCE + 1 : Integer.MAX_VALUE;
        for (Edge edge : edges) {
            boolean output = edge.source().equals(id);
            Position neighbor = positions.get(output ? edge.target() : edge.source());
            int candidate = (int) Math.round(neighbor.y() + (output
                ? edge.targetOrder() - edge.sourceOrder() : edge.sourceOrder() - edge.targetOrder()));
            int change = Math.abs(candidate - current.y());
            if (candidate >= minY && candidate <= maxY && change < distance) {
                bestY = candidate;
                distance = change;
            }
        }
        if (bestY != current.y()) {
            positions.put(id, new Position(current.x(), bestY));
        }
    }
}
