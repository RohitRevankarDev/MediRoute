package com.medroute.logistics;

import com.medroute.model.DispatchModels.BatchPairPlan;
import com.medroute.model.DispatchModels.RebalanceMove;
import com.medroute.model.Enums;
import com.medroute.router.BearingTurnUtil;
import com.medroute.router.GraphRouterService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class LogisticsService {
    private static final double MAX_BATCH_DETOUR_RATIO = 0.25;
    private static final double COLD_CHAIN_MAX_DURATION_MINS = 20.0;

    private final JdbcTemplate jdbcTemplate;
    private final GraphRouterService graphRouterService;

    public LogisticsService(JdbcTemplate jdbcTemplate, GraphRouterService graphRouterService) {
        this.jdbcTemplate = jdbcTemplate;
        this.graphRouterService = graphRouterService;
    }

    public double computeSupplyEtaMins(
            double travelToHubMins, double hubPrepRemainingMins, double travelToDestMins) {
        if (!Double.isFinite(travelToHubMins) || !Double.isFinite(hubPrepRemainingMins)
                || !Double.isFinite(travelToDestMins)
                || travelToHubMins < 0.0 || hubPrepRemainingMins < 0.0 || travelToDestMins < 0.0) {
            throw new IllegalArgumentException("Supply ETA inputs must be finite and non-negative");
        }
        return Math.max(travelToHubMins, hubPrepRemainingMins) + travelToDestMins;
    }

    public List<BatchPairPlan> findTwoStopBatches() {
        List<SupplyRequestCandidate> requests = jdbcTemplate.query(
                "SELECT id, origin_junction_id, req_item_code, cold_chain_required " +
                        "FROM dispatch_requests WHERE status = 'QUEUED' AND request_type = 'MED_ROUTINE' " +
                        "AND priority_tier = 'P4' ORDER BY created_at, id",
                (resultSet, rowNumber) -> new SupplyRequestCandidate(
                        resultSet.getLong("id"),
                        resultSet.getInt("origin_junction_id"),
                        resultSet.getString("req_item_code"),
                        resultSet.getBoolean("cold_chain_required"),
                        Enums.RequestType.MED_ROUTINE,
                        Enums.PriorityTier.P4));

        Map<Integer, SupplyHubCandidate> hubs = new LinkedHashMap<>();
        jdbcTemplate.query(
                "SELECT h.facility_id, f.junction_id, h.avg_prep_mins, h.has_cold_chain, " +
                        "i.item_code, i.qty_available FROM supply_hubs h " +
                        "JOIN facilities f ON f.id = h.facility_id " +
                        "JOIN supply_inventory i ON i.facility_id = h.facility_id " +
                        "WHERE i.qty_available > 0 ORDER BY h.facility_id, i.item_code",
                resultSet -> {
                    int facilityId = resultSet.getInt("facility_id");
                    SupplyHubCandidate hub = hubs.computeIfAbsent(facilityId,
                            ignored -> new SupplyHubCandidate(facilityId,
                                    resultSetInt(resultSet, "junction_id"),
                                    resultSetDouble(resultSet, "avg_prep_mins"),
                                    resultSetBoolean(resultSet, "has_cold_chain"),
                                    new HashMap<>()));
                    hub.inventory().put(resultSet.getString("item_code"), resultSet.getInt("qty_available"));
                });
        return findTwoStopBatches(requests, List.copyOf(hubs.values()), Enums.EngineMode.DIJKSTRA);
    }

    public List<BatchPairPlan> findTwoStopBatches(
            List<SupplyRequestCandidate> requests,
            List<SupplyHubCandidate> hubs,
            Enums.EngineMode engineMode) {
        List<BatchPairPlan> plans = new ArrayList<>();
        for (int firstIndex = 0; firstIndex < requests.size(); firstIndex++) {
            SupplyRequestCandidate first = requests.get(firstIndex);
            if (!eligibleRequest(first)) {
                continue;
            }
            for (int secondIndex = firstIndex + 1; secondIndex < requests.size(); secondIndex++) {
                SupplyRequestCandidate second = requests.get(secondIndex);
                if (!eligibleRequest(second)) {
                    continue;
                }
                BatchPairPlan bestPlan = null;
                for (SupplyHubCandidate hub : hubs) {
                    if (!compatible(first, second, hub)) {
                        continue;
                    }
                    BatchPairPlan plan = evaluatePair(first, second, hub, engineMode);
                    if (plan != null && (bestPlan == null
                            || plan.combinedEtaMins() < bestPlan.combinedEtaMins())) {
                        bestPlan = plan;
                    }
                    BatchPairPlan reversePlan = evaluatePair(second, first, hub, engineMode);
                    if (reversePlan != null && (bestPlan == null
                            || reversePlan.combinedEtaMins() < bestPlan.combinedEtaMins())) {
                        bestPlan = reversePlan;
                    }
                }
                if (bestPlan != null) {
                    plans.add(bestPlan);
                }
            }
        }
        List<BatchPairPlan> selected = new ArrayList<>();
        java.util.Set<Long> pairedRequestIds = new java.util.HashSet<>();
        for (BatchPairPlan plan : plans.stream()
                .sorted(Comparator.comparingDouble(BatchPairPlan::combinedEtaMins)).toList()) {
            if (pairedRequestIds.contains(plan.primaryRequestId())
                    || pairedRequestIds.contains(plan.secondaryRequestId())) {
                continue;
            }
            selected.add(plan);
            pairedRequestIds.add(plan.primaryRequestId());
            pairedRequestIds.add(plan.secondaryRequestId());
        }
        return List.copyOf(selected);
    }

    public List<RebalanceMove> planIdleZoneRebalancing() {
        return planIdleZoneRebalancing(Enums.EngineMode.DIJKSTRA);
    }

    public List<RebalanceMove> planIdleZoneRebalancing(Enums.EngineMode engineMode) {
        Map<String, Integer> idleCounts = new HashMap<>();
        jdbcTemplate.query(
                "SELECT home_zone, COUNT(*) AS idle_count FROM fleet_units " +
                        "WHERE status = 'IDLE' AND unit_class IN ('ALS_AMB', 'BLS_AMB') " +
                        "GROUP BY home_zone ORDER BY home_zone",
                resultSet -> {
                    idleCounts.put(resultSet.getString("home_zone"), resultSet.getInt("idle_count"));
                });
        List<String> allZones = jdbcTemplate.query(
                "SELECT DISTINCT zone FROM junctions ORDER BY zone",
                (resultSet, rowNumber) -> resultSet.getString("zone"));
        List<RebalanceMove> moves = new ArrayList<>();
        for (String underSuppliedZone : allZones) {
            if (idleCounts.getOrDefault(underSuppliedZone, 0) != 0) {
                continue;
            }
            String surplusZone = idleCounts.entrySet().stream()
                    .filter(entry -> entry.getValue() >= 2 && !entry.getKey().equals(underSuppliedZone))
                    .max(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                            .thenComparing(Map.Entry::getKey, Comparator.reverseOrder()))
                    .map(Map.Entry::getKey)
                    .orElse(null);
            if (surplusZone == null) {
                continue;
            }
            List<IdleUnit> units = jdbcTemplate.query(
                    "SELECT id, call_sign, current_junction_id FROM fleet_units " +
                            "WHERE status = 'IDLE' AND unit_class IN ('ALS_AMB', 'BLS_AMB') " +
                            "AND home_zone = ? ORDER BY id",
                    (resultSet, rowNumber) -> new IdleUnit(
                            resultSet.getInt("id"),
                            resultSet.getString("call_sign"),
                            resultSet.getInt("current_junction_id")),
                    surplusZone);
            int targetJunction = centralJunction(underSuppliedZone);
            if (targetJunction < 0) {
                continue;
            }
            for (IdleUnit unit : units) {
                var route = graphRouterService.findRoute(unit.currentJunctionId(), targetJunction, engineMode);
                if (route.reachable()) {
                    moves.add(new RebalanceMove(unit.id(), unit.callSign(), surplusZone,
                            underSuppliedZone, targetJunction, route));
                    idleCounts.put(surplusZone, idleCounts.get(surplusZone) - 1);
                    idleCounts.put(underSuppliedZone, 1);
                    break;
                }
            }
        }
        return List.copyOf(moves);
    }

    private BatchPairPlan evaluatePair(
            SupplyRequestCandidate primary,
            SupplyRequestCandidate secondary,
            SupplyHubCandidate hub,
            Enums.EngineMode engineMode) {
        var firstLeg = graphRouterService.findRoute(hub.junctionId(), primary.destinationJunctionId(), engineMode);
        var secondLeg = graphRouterService.findRoute(
                primary.destinationJunctionId(), secondary.destinationJunctionId(), engineMode);
        var secondaryDirect = graphRouterService.findRoute(
                hub.junctionId(), secondary.destinationJunctionId(), engineMode);
        if (!firstLeg.reachable() || !secondLeg.reachable() || !secondaryDirect.reachable()) {
            return null;
        }
        double combinedEta = hub.avgPrepMins() + firstLeg.etaMins() + secondLeg.etaMins();
        double baseline = Math.max(firstLeg.etaMins(), secondaryDirect.etaMins());
        double detourRatio = baseline <= 0.0 ? 0.0
                : Math.max(0.0, combinedEta - hub.avgPrepMins() - baseline) / baseline;
        boolean coldChainRequired = primary.coldChainRequired() || secondary.coldChainRequired();
        if (detourRatio > MAX_BATCH_DETOUR_RATIO
                || (coldChainRequired && (!hub.hasColdChain()
                || combinedEta > COLD_CHAIN_MAX_DURATION_MINS))) {
            return null;
        }
        return new BatchPairPlan(primary.requestId(), secondary.requestId(),
                UUID.randomUUID().toString(), hub.facilityId(), combinedEta, detourRatio);
    }

    private static boolean eligibleRequest(SupplyRequestCandidate request) {
        return request.requestType() == Enums.RequestType.MED_ROUTINE
                && request.priorityTier() == Enums.PriorityTier.P4
                && request.destinationJunctionId() > 0
                && request.itemCode() != null;
    }

    private static boolean compatible(
            SupplyRequestCandidate first, SupplyRequestCandidate second, SupplyHubCandidate hub) {
        boolean stockAvailable = first.itemCode().equals(second.itemCode())
                ? hub.inventory().getOrDefault(first.itemCode(), 0) >= 2
                : hub.inventory().getOrDefault(first.itemCode(), 0) > 0
                && hub.inventory().getOrDefault(second.itemCode(), 0) > 0;
        return stockAvailable
                && (!(first.coldChainRequired() || second.coldChainRequired()) || hub.hasColdChain());
    }

    private int centralJunction(String zone) {
        List<ZoneJunction> junctions = jdbcTemplate.query(
                "SELECT id, lat, lng FROM junctions WHERE zone = ? ORDER BY id",
                (resultSet, rowNumber) -> new ZoneJunction(
                        resultSet.getInt("id"), resultSet.getDouble("lat"), resultSet.getDouble("lng")),
                zone);
        if (junctions.isEmpty()) {
            return -1;
        }
        double centerLat = junctions.stream().mapToDouble(ZoneJunction::lat).average().orElseThrow();
        double centerLng = junctions.stream().mapToDouble(ZoneJunction::lng).average().orElseThrow();
        return junctions.stream()
                .min(Comparator.comparingDouble((ZoneJunction junction) ->
                                BearingTurnUtil.haversineKm(centerLat, centerLng, junction.lat(), junction.lng()))
                        .thenComparingInt(ZoneJunction::id))
                .orElseThrow().id();
    }

    private static int resultSetInt(java.sql.ResultSet resultSet, String column) {
        try {
            return resultSet.getInt(column);
        } catch (java.sql.SQLException exception) {
            throw new IllegalStateException("Could not read supply hub column " + column, exception);
        }
    }

    private static double resultSetDouble(java.sql.ResultSet resultSet, String column) {
        try {
            return resultSet.getDouble(column);
        } catch (java.sql.SQLException exception) {
            throw new IllegalStateException("Could not read supply hub column " + column, exception);
        }
    }

    private static boolean resultSetBoolean(java.sql.ResultSet resultSet, String column) {
        try {
            return resultSet.getBoolean(column);
        } catch (java.sql.SQLException exception) {
            throw new IllegalStateException("Could not read supply hub column " + column, exception);
        }
    }

    public record SupplyRequestCandidate(
            long requestId,
            int destinationJunctionId,
            String itemCode,
            boolean coldChainRequired,
            Enums.RequestType requestType,
            Enums.PriorityTier priorityTier) {
    }

    public record SupplyHubCandidate(
            int facilityId,
            int junctionId,
            double avgPrepMins,
            boolean hasColdChain,
            Map<String, Integer> inventory) {
    }

    private record IdleUnit(int id, String callSign, int currentJunctionId) {
    }

    private record ZoneJunction(int id, double lat, double lng) {
    }
}
