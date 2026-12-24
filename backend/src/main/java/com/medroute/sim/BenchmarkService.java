package com.medroute.sim;

import com.medroute.config.LiveWebSocketHandler;
import com.medroute.dispatch.DispatchService;
import com.medroute.model.Enums;
import com.medroute.router.BearingTurnUtil;
import com.medroute.router.GraphRouterService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

@Service
public class BenchmarkService {
    private static final int EVENT_COUNT = 250;
    private static final double P4_ON_TIME_LIMIT_MINS = 20.0;

    private final JdbcTemplate jdbcTemplate;
    private final GraphRouterService graphRouterService;
    private final DispatchService dispatchService;
    private final LiveWebSocketHandler liveWebSocketHandler;

    public BenchmarkService(
            JdbcTemplate jdbcTemplate,
            GraphRouterService graphRouterService,
            DispatchService dispatchService,
            LiveWebSocketHandler liveWebSocketHandler) {
        this.jdbcTemplate = jdbcTemplate;
        this.graphRouterService = graphRouterService;
        this.dispatchService = dispatchService;
        this.liveWebSocketHandler = liveWebSocketHandler;
    }

    public Map<String, Object> runBenchmark() {
        GraphRouterService.GraphSnapshot sourceGraph = graphRouterService.getCurrentGraphSnapshot();
        if (sourceGraph.junctions().isEmpty() || sourceGraph.edgesById().isEmpty()) {
            throw new IllegalStateException("The city graph must be loaded before benchmarking");
        }
        List<Hospital> hospitals = loadHospitals();
        if (hospitals.isEmpty()) {
            throw new IllegalStateException("No hospital capacity rows are available for benchmarking");
        }
        List<BenchmarkEvent> events = createEvents(sourceGraph);
        List<Map<String, Object>> results = new ArrayList<>();
        for (Enums.EngineMode mode : Enums.EngineMode.values()) {
            results.add(runEngine(mode, sourceGraph, hospitals, events));
        }
        String benchmarkRunId = "benchmark-" + UUID.randomUUID();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("benchmarkRunId", benchmarkRunId);
        report.put("seed", 42);
        report.put("totalEvents", EVENT_COUNT);
        report.put("results", List.copyOf(results));
        dispatchService.logEvent(benchmarkRunId, 0.0, "BENCHMARK_DONE", null, null, report);
        liveWebSocketHandler.broadcast("benchmark_done", report);
        return report;
    }

    private List<Hospital> loadHospitals() {
        return jdbcTemplate.query(
                "SELECT f.id, f.junction_id, hc.trauma_level, hc.icu_beds, hc.general_beds " +
                        "FROM facilities f JOIN hospital_capacity hc ON hc.facility_id = f.id " +
                        "WHERE f.facility_type = 'HOSPITAL' ORDER BY f.id",
                (resultSet, rowNumber) -> new Hospital(
                        resultSet.getInt("id"),
                        resultSet.getInt("junction_id"),
                        resultSet.getInt("trauma_level"),
                        resultSet.getInt("icu_beds"),
                        resultSet.getInt("general_beds")));
    }

    private List<BenchmarkEvent> createEvents(GraphRouterService.GraphSnapshot graph) {
        Random random = new Random(42);
        List<Integer> junctionIds = graph.junctions().keySet().stream().sorted().toList();
        List<GraphRouterService.EdgeSnapshot> roadCandidates = graph.edgesById().values().stream()
                .filter(edge -> edge.roadType().toLowerCase().contains("highway")
                        || edge.roadType().toLowerCase().contains("primary")
                        || edge.name().toLowerCase().contains("central"))
                .sorted(Comparator.comparingInt(GraphRouterService.EdgeSnapshot::id))
                .toList();
        List<GraphRouterService.EdgeSnapshot> edges = graph.edgesById().values().stream()
                .sorted(Comparator.comparingInt(GraphRouterService.EdgeSnapshot::id))
                .toList();
        List<Integer> disruptionRoadIds = roadCandidates.isEmpty()
                ? List.of(edges.get(0).id(), edges.get(edges.size() - 1).id())
                : List.of(roadCandidates.get(0).id(), roadCandidates.get(roadCandidates.size() - 1).id());
        int crashOrigin = roadCandidates.isEmpty()
                ? junctionIds.get(junctionIds.size() / 2)
                : roadCandidates.get(roadCandidates.size() / 2).fromId();
        List<BenchmarkEvent> events = new ArrayList<>(EVENT_COUNT);
        for (int index = 0; index < EVENT_COUNT; index++) {
            if (index == 100 || index == 190) {
                events.add(new BenchmarkEvent(EventType.ROADBLOCK, -1,
                        Enums.PriorityTier.P4, disruptionRoadIds.get(index == 100 ? 0 : 1)));
                continue;
            }
            boolean crashSurge = index >= 60 && index < 66;
            int origin = crashSurge ? crashOrigin : junctionIds.get(random.nextInt(junctionIds.size()));
            Enums.PriorityTier tier = crashSurge
                    ? (index < 63 ? Enums.PriorityTier.P1 : Enums.PriorityTier.P2)
                    : Enums.PriorityTier.values()[random.nextInt(Enums.PriorityTier.values().length)];
            events.add(new BenchmarkEvent(EventType.EMERGENCY, origin, tier, null));
        }
        return List.copyOf(events);
    }

    private Map<String, Object> runEngine(
            Enums.EngineMode mode,
            GraphRouterService.GraphSnapshot sourceGraph,
            List<Hospital> initialHospitals,
            List<BenchmarkEvent> events) {
        Map<Integer, GraphRouterService.EdgeSnapshot> clonedEdges =
                new HashMap<>(sourceGraph.edgesById());
        Set<Integer> blockedEdges = new HashSet<>(sourceGraph.edgesById().values().stream()
                .filter(GraphRouterService.EdgeSnapshot::isBlocked)
                .map(GraphRouterService.EdgeSnapshot::id)
                .toList());
        Map<Integer, MutableCapacity> capacities = new HashMap<>();
        for (Hospital hospital : initialHospitals) {
            capacities.put(hospital.facilityId(),
                    new MutableCapacity(hospital.icuBeds(), hospital.generalBeds()));
        }
        List<Double> etaSamples = new ArrayList<>();
        long redirects = 0;
        long p4Events = 0;
        long p4OnTime = 0;
        long nodesExplored = 0;
        double computeMillis = 0.0;
        int doubleBookings = 0;

        for (BenchmarkEvent event : events) {
            if (event.type() == EventType.ROADBLOCK) {
                blockedEdges.add(event.roadId());
                continue;
            }
            if (event.priorityTier() == Enums.PriorityTier.P4) {
                p4Events++;
            }
            int requiredTrauma = requiredTraumaLevel(event.priorityTier());
            String bedType = event.priorityTier() == Enums.PriorityTier.P1 ? "ICU" : "GENERAL";
            HospitalRoute fastestSuitable = null;
            HospitalRoute selected = null;
            for (Hospital hospital : initialHospitals) {
                if (hospital.traumaLevel() < requiredTrauma) {
                    continue;
                }
                long startedAt = System.nanoTime();
                RouteMetrics route = route(sourceGraph, clonedEdges, blockedEdges,
                        event.originJunctionId(), hospital.junctionId(), mode);
                computeMillis += (System.nanoTime() - startedAt) / 1_000_000.0;
                if (!route.reachable()) {
                    continue;
                }
                HospitalRoute candidate = new HospitalRoute(hospital, route);
                if (fastestSuitable == null || route.etaMins() < fastestSuitable.route().etaMins()) {
                    fastestSuitable = candidate;
                }
                MutableCapacity capacity = capacities.get(hospital.facilityId());
                boolean hasCapacity = "ICU".equals(bedType)
                        ? capacity.icuBeds > 0 : capacity.generalBeds > 0;
                if (hasCapacity && (selected == null
                        || route.etaMins() < selected.route().etaMins())) {
                    selected = candidate;
                }
            }
            if (selected == null) {
                continue;
            }
            MutableCapacity selectedCapacity = capacities.get(selected.hospital().facilityId());
            if ("ICU".equals(bedType)) {
                if (selectedCapacity.icuBeds <= 0) {
                    doubleBookings++;
                    continue;
                }
                selectedCapacity.icuBeds--;
            } else {
                if (selectedCapacity.generalBeds <= 0) {
                    doubleBookings++;
                    continue;
                }
                selectedCapacity.generalBeds--;
            }
            if (fastestSuitable != null
                    && fastestSuitable.hospital().facilityId() != selected.hospital().facilityId()) {
                redirects++;
            }
            double eta = selected.route().etaMins();
            etaSamples.add(eta);
            nodesExplored += selected.route().nodesExplored();
            if (event.priorityTier() == Enums.PriorityTier.P4 && eta <= P4_ON_TIME_LIMIT_MINS) {
                p4OnTime++;
            }
        }

        etaSamples.sort(Double::compareTo);
        double averageEta = etaSamples.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double p95Eta = etaSamples.isEmpty()
                ? 0.0 : etaSamples.get(Math.max(0, (int) Math.ceil(etaSamples.size() * 0.95) - 1));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("engineMode", mode.name());
        result.put("totalEvents", events.size());
        result.put("avgEtaMins", averageEta);
        result.put("p95EtaMins", p95Eta);
        result.put("hospitalRedirects", redirects);
        result.put("p4OnTimePct", p4Events == 0 ? 0.0 : 100.0 * p4OnTime / p4Events);
        result.put("doubleBookings", doubleBookings);
        result.put("avgNodesExplored", etaSamples.isEmpty() ? 0.0 : (double) nodesExplored / etaSamples.size());
        result.put("avgComputeMs", events.isEmpty() ? 0.0 : computeMillis / events.size());
        result.put("assignedEvents", etaSamples.size());
        return result;
    }

    private static RouteMetrics route(
            GraphRouterService.GraphSnapshot graph,
            Map<Integer, GraphRouterService.EdgeSnapshot> edges,
            Set<Integer> blockedEdges,
            int startId,
            int endId,
            Enums.EngineMode mode) {
        GraphRouterService.JunctionSnapshot start = graph.junctions().get(startId);
        GraphRouterService.JunctionSnapshot end = graph.junctions().get(endId);
        if (start == null || end == null) {
            return RouteMetrics.unreachable();
        }
        if (mode == Enums.EngineMode.NAIVE) {
            double distance = BearingTurnUtil.haversineKm(start.lat(), start.lng(), end.lat(), end.lng());
            return new RouteMetrics(true, distance / 0.5, distance, startId == endId ? 1 : 2);
        }
        if (startId == endId) {
            return new RouteMetrics(true, 0.0, 0.0, 1);
        }
        Map<Integer, List<GraphRouterService.EdgeSnapshot>> outgoing = new HashMap<>();
        edges.values().stream()
                .filter(edge -> !blockedEdges.contains(edge.id()))
                .forEach(edge -> outgoing.computeIfAbsent(edge.fromId(), ignored -> new ArrayList<>()).add(edge));
        Map<Integer, Double> costs = new HashMap<>();
        Map<Integer, Integer> predecessor = new HashMap<>();
        Map<Integer, GraphRouterService.EdgeSnapshot> predecessorEdge = new HashMap<>();
        Set<Integer> settled = new HashSet<>();
        PriorityQueue<QueueEntry> queue = new PriorityQueue<>(
                Comparator.comparingDouble(QueueEntry::priority)
                        .thenComparingDouble(QueueEntry::cost)
                        .thenComparingInt(QueueEntry::nodeId));
        costs.put(startId, 0.0);
        queue.add(new QueueEntry(startId, 0.0, heuristic(graph, startId, endId, mode)));
        int explored = 0;
        while (!queue.isEmpty()) {
            QueueEntry current = queue.poll();
            if (current.cost() > costs.getOrDefault(current.nodeId(), Double.POSITIVE_INFINITY)
                    || !settled.add(current.nodeId())) {
                continue;
            }
            explored++;
            if (current.nodeId() == endId) {
                break;
            }
            for (GraphRouterService.EdgeSnapshot edge :
                    outgoing.getOrDefault(current.nodeId(), List.of())) {
                if (settled.contains(edge.toId())) {
                    continue;
                }
                double candidate = current.cost() + edge.baseMins() * edge.trafficMultiplier();
                if (candidate < costs.getOrDefault(edge.toId(), Double.POSITIVE_INFINITY)) {
                    costs.put(edge.toId(), candidate);
                    predecessor.put(edge.toId(), current.nodeId());
                    predecessorEdge.put(edge.toId(), edge);
                    queue.add(new QueueEntry(edge.toId(), candidate,
                            candidate + heuristic(graph, edge.toId(), endId, mode)));
                }
            }
        }
        if (!costs.containsKey(endId)) {
            return new RouteMetrics(false, 0.0, 0.0, explored);
        }
        double distance = 0.0;
        int cursor = endId;
        while (cursor != startId) {
            GraphRouterService.EdgeSnapshot edge = predecessorEdge.get(cursor);
            Integer previous = predecessor.get(cursor);
            if (edge == null || previous == null) {
                return RouteMetrics.unreachable();
            }
            distance += edge.distanceKm();
            cursor = previous;
        }
        return new RouteMetrics(true, costs.get(endId), distance, explored);
    }

    private static double heuristic(
            GraphRouterService.GraphSnapshot graph, int fromId, int toId, Enums.EngineMode mode) {
        if (mode != Enums.EngineMode.ASTAR || graph.maxSpeedKmPerMin() <= 0.0) {
            return 0.0;
        }
        GraphRouterService.JunctionSnapshot from = graph.junctions().get(fromId);
        GraphRouterService.JunctionSnapshot to = graph.junctions().get(toId);
        return BearingTurnUtil.haversineKm(from.lat(), from.lng(), to.lat(), to.lng())
                / graph.maxSpeedKmPerMin();
    }

    private static int requiredTraumaLevel(Enums.PriorityTier tier) {
        return switch (tier) {
            case P1 -> 3;
            case P2 -> 2;
            case P3, P4 -> 1;
        };
    }

    private enum EventType {
        EMERGENCY,
        ROADBLOCK
    }

    private record BenchmarkEvent(
            EventType type,
            int originJunctionId,
            Enums.PriorityTier priorityTier,
            Integer roadId) {
    }

    private record Hospital(int facilityId, int junctionId, int traumaLevel, int icuBeds, int generalBeds) {
    }

    private record HospitalRoute(Hospital hospital, RouteMetrics route) {
    }

    private record RouteMetrics(boolean reachable, double etaMins, double distanceKm, int nodesExplored) {
        private static RouteMetrics unreachable() {
            return new RouteMetrics(false, 0.0, 0.0, 0);
        }
    }

    private record QueueEntry(int nodeId, double cost, double priority) {
    }

    private static final class MutableCapacity {
        private int icuBeds;
        private int generalBeds;

        private MutableCapacity(int icuBeds, int generalBeds) {
            this.icuBeds = icuBeds;
            this.generalBeds = generalBeds;
        }
    }
}
