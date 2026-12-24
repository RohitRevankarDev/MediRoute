package com.medroute.router;

import com.medroute.model.DispatchModels.RouteResult;
import com.medroute.model.DispatchModels.TurnInstruction;
import com.medroute.model.Enums;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class GraphRouterService {
    public static final double HERD_ALPHA = 0.35;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final AtomicReference<GraphSnapshot> graphReference;
    private final ConcurrentHashMap<Integer, AtomicInteger> activeUnitsOnEdge = new ConcurrentHashMap<>();

    @Autowired
    public GraphRouterService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.graphReference = new AtomicReference<>(new GraphSnapshot(Map.of(), Map.of(), Map.of(), 0.0));
    }

    private GraphRouterService(GraphSnapshot graphSnapshot) {
        this.jdbcTemplate = null;
        this.objectMapper = null;
        this.graphReference = new AtomicReference<>(Objects.requireNonNull(graphSnapshot, "graphSnapshot"));
    }

    public static GraphRouterService withGraphSnapshot(GraphSnapshot graphSnapshot) {
        return new GraphRouterService(graphSnapshot);
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(0)
    public void reloadAfterSeeding() {
        reloadGraph();
    }

    public synchronized void reloadGraph() {
        List<JunctionSnapshot> junctionList = jdbcTemplate.query(
                "SELECT id, name, zone, lat, lng FROM junctions ORDER BY id",
                (resultSet, rowNumber) -> new JunctionSnapshot(
                        resultSet.getInt("id"),
                        resultSet.getString("name"),
                        resultSet.getString("zone"),
                        resultSet.getDouble("lat"),
                        resultSet.getDouble("lng")));
        List<EdgeSnapshot> edgeList = jdbcTemplate.query(
                "SELECT id, from_id, to_id, name, road_type, distance_km, base_mins, " +
                        "traffic_multiplier, is_blocked, geometry_json FROM roads ORDER BY id",
                (resultSet, rowNumber) -> {
                    List<List<Double>> geometry = objectMapper.readValue(
                            resultSet.getString("geometry_json"),
                            new TypeReference<List<List<Double>>>() {
                            });
                    return new EdgeSnapshot(
                            resultSet.getInt("id"),
                            resultSet.getInt("from_id"),
                            resultSet.getInt("to_id"),
                            resultSet.getString("name"),
                            resultSet.getString("road_type"),
                            resultSet.getDouble("distance_km"),
                            resultSet.getDouble("base_mins"),
                            resultSet.getDouble("traffic_multiplier"),
                            resultSet.getBoolean("is_blocked"),
                            geometry == null ? List.of() : geometry);
                });

        Map<Integer, JunctionSnapshot> junctions = new HashMap<>();
        for (JunctionSnapshot junction : junctionList) {
            junctions.put(junction.id(), junction);
        }
        Map<Integer, EdgeSnapshot> edgesById = new HashMap<>();
        Map<Integer, List<EdgeSnapshot>> outgoing = new HashMap<>();
        double maxSpeed = 0.0;
        for (EdgeSnapshot edge : edgeList) {
            if (!junctions.containsKey(edge.fromId()) || !junctions.containsKey(edge.toId())) {
                throw new IllegalStateException("Road " + edge.id() + " references a missing junction");
            }
            if (!Double.isFinite(edge.trafficMultiplier()) || edge.trafficMultiplier() < 1.0) {
                throw new IllegalStateException("Road " + edge.id() + " has an invalid traffic multiplier");
            }
            if (!Double.isFinite(edge.distanceKm()) || edge.distanceKm() < 0.0
                    || !Double.isFinite(edge.baseMins()) || edge.baseMins() <= 0.0) {
                throw new IllegalStateException("Road " + edge.id() + " has invalid distance or travel time");
            }
            edgesById.put(edge.id(), edge);
            outgoing.computeIfAbsent(edge.fromId(), ignored -> new ArrayList<>()).add(edge);
            if (edge.baseMins() > 0.0 && edge.distanceKm() >= 0.0) {
                maxSpeed = Math.max(maxSpeed, edge.distanceKm() / edge.baseMins());
            }
        }
        Map<Integer, List<EdgeSnapshot>> immutableOutgoing = new HashMap<>();
        outgoing.forEach((junctionId, edges) -> {
            edges.sort(Comparator.comparingInt(EdgeSnapshot::id));
            immutableOutgoing.put(junctionId, List.copyOf(edges));
        });
        graphReference.set(new GraphSnapshot(junctions, edgesById, immutableOutgoing, maxSpeed));
    }

    public RouteResult findRoute(int startNodeId, int endNodeId, Enums.EngineMode mode) {
        long startTime = System.nanoTime();
        GraphSnapshot graph = graphReference.get();
        if (mode == null || !graph.junctions().containsKey(startNodeId)
                || !graph.junctions().containsKey(endNodeId)) {
            return unreachable(mode, System.nanoTime() - startTime, 0);
        }
        if (mode == Enums.EngineMode.NAIVE) {
            return naiveRoute(graph, startNodeId, endNodeId, startTime);
        }
        Map<Integer, Integer> herdCounts = new HashMap<>();
        activeUnitsOnEdge.forEach((edgeId, count) -> herdCounts.put(edgeId, Math.max(0, count.get())));
        if (startNodeId == endNodeId) {
            JunctionSnapshot junction = graph.junctions().get(startNodeId);
            return buildRoute(graph, mode, List.of(startNodeId), List.of(), 0.0, 0.0, 1,
                    startTime, List.of(point(junction.lng(), junction.lat())));
        }

        Map<Integer, Double> bestCosts = new HashMap<>();
        Map<Integer, Integer> previousNodes = new HashMap<>();
        Map<Integer, EdgeSnapshot> previousEdges = new HashMap<>();
        Set<Integer> settled = new HashSet<>();
        PriorityQueue<QueueEntry> queue = new PriorityQueue<>(
                Comparator.comparingDouble(QueueEntry::priority)
                        .thenComparingDouble(QueueEntry::cost)
                        .thenComparingInt(QueueEntry::nodeId));
        bestCosts.put(startNodeId, 0.0);
        queue.add(new QueueEntry(startNodeId, 0.0,
                heuristic(graph, startNodeId, endNodeId, mode)));
        int nodesExplored = 0;

        while (!queue.isEmpty()) {
            QueueEntry current = queue.poll();
            if (current.cost() > bestCosts.getOrDefault(current.nodeId(), Double.POSITIVE_INFINITY)
                    || !settled.add(current.nodeId())) {
                continue;
            }
            nodesExplored++;
            if (current.nodeId() == endNodeId) {
                break;
            }
            for (EdgeSnapshot edge : graph.outgoingEdges().getOrDefault(current.nodeId(), List.of())) {
                if (edge.isBlocked() || settled.contains(edge.toId())) {
                    continue;
                }
                double candidateCost = current.cost() + edgeWeight(edge, herdCounts);
                if (candidateCost < bestCosts.getOrDefault(edge.toId(), Double.POSITIVE_INFINITY)) {
                    bestCosts.put(edge.toId(), candidateCost);
                    previousNodes.put(edge.toId(), current.nodeId());
                    previousEdges.put(edge.toId(), edge);
                    queue.add(new QueueEntry(edge.toId(), candidateCost,
                            candidateCost + heuristic(graph, edge.toId(), endNodeId, mode)));
                }
            }
        }

        if (!bestCosts.containsKey(endNodeId)) {
            return unreachable(mode, System.nanoTime() - startTime, nodesExplored);
        }
        List<Integer> nodeIds = new ArrayList<>();
        List<EdgeSnapshot> routeEdges = new ArrayList<>();
        int currentNode = endNodeId;
        nodeIds.add(currentNode);
        while (currentNode != startNodeId) {
            EdgeSnapshot edge = previousEdges.get(currentNode);
            Integer previousNode = previousNodes.get(currentNode);
            if (edge == null || previousNode == null) {
                return unreachable(mode, System.nanoTime() - startTime, nodesExplored);
            }
            routeEdges.add(edge);
            currentNode = previousNode;
            nodeIds.add(currentNode);
        }
        Collections.reverse(nodeIds);
        Collections.reverse(routeEdges);

        List<Integer> edgeIds = routeEdges.stream().map(EdgeSnapshot::id).toList();
        List<double[]> polyline = buildPolyline(graph, nodeIds, routeEdges);
        double distanceKm = routeEdges.stream().mapToDouble(EdgeSnapshot::distanceKm).sum();
        double etaMins = bestCosts.get(endNodeId);
        return buildRoute(graph, mode, nodeIds, edgeIds, etaMins, distanceKm, nodesExplored,
                startTime, polyline, routeEdges);
    }

    public int nearestJunctionId(double lat, double lng) {
        return graphReference.get().junctions().values().stream()
                .min(Comparator.comparingDouble((JunctionSnapshot junction) ->
                                BearingTurnUtil.haversineKm(lat, lng, junction.lat(), junction.lng()))
                        .thenComparingInt(JunctionSnapshot::id))
                .map(JunctionSnapshot::id)
                .orElse(-1);
    }

    public void registerActiveEdges(List<Integer> edgeIds) {
        if (edgeIds == null) {
            return;
        }
        for (Integer edgeId : new LinkedHashSet<>(edgeIds)) {
            if (edgeId != null && graphReference.get().edgesById().containsKey(edgeId)) {
                activeUnitsOnEdge.compute(edgeId, (ignored, count) -> {
                    if (count == null) {
                        return new AtomicInteger(1);
                    }
                    count.incrementAndGet();
                    return count;
                });
            }
        }
    }

    public void releaseActiveEdges(List<Integer> edgeIds) {
        if (edgeIds == null) {
            return;
        }
        for (Integer edgeId : new LinkedHashSet<>(edgeIds)) {
            if (edgeId != null) {
                activeUnitsOnEdge.computeIfPresent(edgeId, (ignored, count) -> {
                    int remaining = count.decrementAndGet();
                    return remaining <= 0 ? null : count;
                });
            }
        }
    }

    public void updateEdgeState(int roadId, boolean isBlocked, double trafficMultiplier) {
        if (!Double.isFinite(trafficMultiplier) || trafficMultiplier < 1.0) {
            throw new IllegalArgumentException("Traffic multiplier must be finite and at least 1.0");
        }
        graphReference.updateAndGet(current -> {
            EdgeSnapshot oldEdge = current.edgesById().get(roadId);
            if (oldEdge == null) {
                throw new IllegalArgumentException("Unknown road id: " + roadId);
            }
            EdgeSnapshot updated = new EdgeSnapshot(oldEdge.id(), oldEdge.fromId(), oldEdge.toId(),
                    oldEdge.name(), oldEdge.roadType(), oldEdge.distanceKm(), oldEdge.baseMins(),
                    trafficMultiplier, isBlocked, oldEdge.geometry());
            Map<Integer, EdgeSnapshot> edgesById = new HashMap<>(current.edgesById());
            edgesById.put(roadId, updated);
            Map<Integer, List<EdgeSnapshot>> outgoing = new HashMap<>();
            current.outgoingEdges().forEach((junctionId, edges) -> outgoing.put(junctionId,
                    edges.stream().map(edge -> edge.id() == roadId ? updated : edge).toList()));
            return new GraphSnapshot(current.junctions(), edgesById, outgoing, current.maxSpeedKmPerMin());
        });
    }

    public GraphSnapshot getCurrentGraphSnapshot() {
        return graphReference.get();
    }

    public boolean isEdgeInPath(List<Integer> edgeIds, int roadId) {
        return edgeIds != null && edgeIds.contains(roadId);
    }

    public int getActiveUnitsOnEdge(int roadId) {
        AtomicInteger active = activeUnitsOnEdge.get(roadId);
        return active == null ? 0 : Math.max(0, active.get());
    }

    private static double edgeWeight(EdgeSnapshot edge, Map<Integer, Integer> herdCounts) {
        return edge.baseMins() * edge.trafficMultiplier()
                + HERD_ALPHA * herdCounts.getOrDefault(edge.id(), 0);
    }

    private static double heuristic(
            GraphSnapshot graph, int fromId, int toId, Enums.EngineMode mode) {
        if (mode != Enums.EngineMode.ASTAR || graph.maxSpeedKmPerMin() <= 0.0) {
            return 0.0;
        }
        JunctionSnapshot from = graph.junctions().get(fromId);
        JunctionSnapshot to = graph.junctions().get(toId);
        return BearingTurnUtil.haversineKm(from.lat(), from.lng(), to.lat(), to.lng())
                / graph.maxSpeedKmPerMin();
    }

    private RouteResult naiveRoute(GraphSnapshot graph, int startId, int endId, long startTime) {
        JunctionSnapshot start = graph.junctions().get(startId);
        JunctionSnapshot end = graph.junctions().get(endId);
        double distanceKm = BearingTurnUtil.haversineKm(start.lat(), start.lng(), end.lat(), end.lng());
        List<Integer> nodeIds = startId == endId ? List.of(startId) : List.of(startId, endId);
        List<double[]> polyline = startId == endId
                ? List.of(point(start.lng(), start.lat()))
                : List.of(point(start.lng(), start.lat()), point(end.lng(), end.lat()));
        return buildRoute(graph, Enums.EngineMode.NAIVE, nodeIds, List.of(),
                distanceKm / 0.5, distanceKm, nodeIds.size(), startTime, polyline, List.of());
    }

    private List<double[]> buildPolyline(
            GraphSnapshot graph, List<Integer> nodeIds, List<EdgeSnapshot> routeEdges) {
        List<double[]> points = new ArrayList<>();
        for (EdgeSnapshot edge : routeEdges) {
            if (edge.geometry().isEmpty()) {
                JunctionSnapshot from = graph.junctions().get(edge.fromId());
                JunctionSnapshot to = graph.junctions().get(edge.toId());
                appendPoint(points, point(from.lng(), from.lat()));
                appendPoint(points, point(to.lng(), to.lat()));
            } else {
                for (List<Double> coordinate : edge.geometry()) {
                    if (coordinate.size() >= 2) {
                        appendPoint(points, point(coordinate.get(0), coordinate.get(1)));
                    }
                }
            }
        }
        if (points.isEmpty()) {
            for (Integer nodeId : nodeIds) {
                JunctionSnapshot junction = graph.junctions().get(nodeId);
                appendPoint(points, point(junction.lng(), junction.lat()));
            }
        }
        return List.copyOf(points);
    }

    private static void appendPoint(List<double[]> points, double[] candidate) {
        if (points.isEmpty()) {
            points.add(candidate);
            return;
        }
        double[] previous = points.get(points.size() - 1);
        if (Math.abs(previous[0] - candidate[0]) > 1.0e-10
                || Math.abs(previous[1] - candidate[1]) > 1.0e-10) {
            points.add(candidate);
        }
    }

    private RouteResult buildRoute(
            GraphSnapshot graph,
            Enums.EngineMode mode,
            List<Integer> nodeIds,
            List<Integer> edgeIds,
            double etaMins,
            double distanceKm,
            int nodesExplored,
            long startTime,
            List<double[]> polyline) {
        return buildRoute(graph, mode, nodeIds, edgeIds, etaMins, distanceKm, nodesExplored,
                startTime, polyline, List.of());
    }

    private RouteResult buildRoute(
            GraphSnapshot graph,
            Enums.EngineMode mode,
            List<Integer> nodeIds,
            List<Integer> edgeIds,
            double etaMins,
            double distanceKm,
            int nodesExplored,
            long startTime,
            List<double[]> polyline,
            List<EdgeSnapshot> routeEdges) {
        List<TurnInstruction> turns = BearingTurnUtil.buildTurns(nodeIds, routeEdges, graph.junctions());
        return new RouteResult(true, mode, List.copyOf(nodeIds), List.copyOf(edgeIds),
                List.copyOf(polyline), etaMins, distanceKm, nodesExplored,
                elapsedMillis(startTime), turns);
    }

    private static RouteResult unreachable(Enums.EngineMode mode, long elapsedNanos, int nodesExplored) {
        return new RouteResult(false, mode, List.of(), List.of(), List.of(), 0.0, 0.0,
                nodesExplored, elapsedNanos / 1_000_000.0, List.of());
    }

    private static double elapsedMillis(long startTime) {
        return (System.nanoTime() - startTime) / 1_000_000.0;
    }

    private static double[] point(double lng, double lat) {
        return new double[]{lng, lat};
    }

    public record JunctionSnapshot(int id, String name, String zone, double lat, double lng) {
    }

    public record EdgeSnapshot(
            int id,
            int fromId,
            int toId,
            String name,
            String roadType,
            double distanceKm,
            double baseMins,
            double trafficMultiplier,
            boolean isBlocked,
            List<List<Double>> geometry) {
        public EdgeSnapshot {
            geometry = geometry == null
                    ? List.of()
                    : geometry.stream().map(List::copyOf).toList();
        }
    }

    public record GraphSnapshot(
            Map<Integer, JunctionSnapshot> junctions,
            Map<Integer, EdgeSnapshot> edgesById,
            Map<Integer, List<EdgeSnapshot>> outgoingEdges,
            double maxSpeedKmPerMin) {
        public GraphSnapshot {
            junctions = Map.copyOf(junctions);
            edgesById = Map.copyOf(edgesById);
            Map<Integer, List<EdgeSnapshot>> immutableOutgoing = new HashMap<>();
            outgoingEdges.forEach((junctionId, edges) -> immutableOutgoing.put(junctionId, List.copyOf(edges)));
            outgoingEdges = Map.copyOf(immutableOutgoing);
        }
    }

    private record QueueEntry(int nodeId, double cost, double priority) {
    }
}
