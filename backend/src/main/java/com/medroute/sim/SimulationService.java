package com.medroute.sim;

import com.medroute.config.AppProperties;
import com.medroute.config.LiveWebSocketHandler;
import com.medroute.dispatch.DispatchService;
import com.medroute.logistics.LogisticsService;
import com.medroute.model.CityGraphData;
import com.medroute.model.DispatchModels.CreateRequestCommand;
import com.medroute.model.DispatchModels.DispatchOutcome;
import com.medroute.model.DispatchModels.RerouteAlert;
import com.medroute.model.DispatchModels.RouteResult;
import com.medroute.model.Enums;
import com.medroute.routing.TrafficRoute;
import com.medroute.router.GraphRouterService;
import com.medroute.triage.TriageService;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class SimulationService {
    private static final System.Logger LOGGER =
            System.getLogger(SimulationService.class.getName());
    private static final int SNAPSHOT_INTERVAL_TICKS = 5;
    private static final int REBALANCE_INTERVAL_TICKS = 15;
    private static final double RUSH_HOUR_MULTIPLIER = 1.5;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final DispatchService dispatchService;
    private final LogisticsService logisticsService;
    private final GraphRouterService graphRouterService;
    private final LiveWebSocketHandler liveWebSocketHandler;
    private final ObjectMapper objectMapper;
    private final AppProperties appProperties;
    private final ScheduledExecutorService scheduler;
    private final AtomicLong tickCount = new AtomicLong();
    private final Random random = new Random(42);
    private final Map<Integer, Double> rushHourBaseMultipliers = new HashMap<>();

    private volatile SimulationState state =
            new SimulationState(UUID.randomUUID().toString(), false, 1, false, 0.0, Enums.EngineMode.DIJKSTRA);

    public SimulationService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            DispatchService dispatchService,
            LogisticsService logisticsService,
            GraphRouterService graphRouterService,
            LiveWebSocketHandler liveWebSocketHandler,
            ObjectMapper objectMapper,
            AppProperties appProperties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.dispatchService = dispatchService;
        this.logisticsService = logisticsService;
        this.graphRouterService = graphRouterService;
        this.liveWebSocketHandler = liveWebSocketHandler;
        this.objectMapper = objectMapper;
        this.appProperties = appProperties;
        ThreadFactory threadFactory = task -> {
            Thread thread = new Thread(task, "medroute-simulation");
            thread.setDaemon(true);
            return thread;
        };
        this.scheduler = Executors.newSingleThreadScheduledExecutor(threadFactory);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startScheduler() {
        scheduler.scheduleWithFixedDelay(this::runTickSafely, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stopScheduler() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOGGER.log(System.Logger.Level.WARNING, "Simulation scheduler did not stop within five seconds");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            LOGGER.log(System.Logger.Level.WARNING, "Interrupted while stopping simulation scheduler");
        }
    }

    public synchronized Map<String, Object> control(
            String action, Integer requestedSpeed, Boolean requestedRushHour, Enums.EngineMode requestedEngineMode) {
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("Simulation action is required");
        }
        String normalizedAction = action.trim().toLowerCase();
        switch (normalizedAction) {
            case "start" -> state = state.withRunning(true);
            case "pause" -> state = state.withRunning(false);
            case "speed" -> {
                if (requestedSpeed == null || !Set.of(1, 5, 10).contains(requestedSpeed)) {
                    throw new IllegalArgumentException("Simulation speed must be 1, 5, or 10");
                }
                state = state.withSpeed(requestedSpeed);
            }
            case "rushhour" -> {
                if (requestedRushHour == null) {
                    throw new IllegalArgumentException("rushHour action requires a boolean rushHour value");
                }
                if (state.rushHour() != requestedRushHour) {
                    state = state.withRushHour(requestedRushHour);
                    applyRushHour(requestedRushHour);
                }
            }
            case "enginemode" -> {
                if (requestedEngineMode == null) {
                    throw new IllegalArgumentException("engineMode action requires an engineMode value");
                }
                state = state.withEngineMode(requestedEngineMode);
            }
            case "chaosmode" -> triggerChaosMode();
            case "reset" -> resetSimulation();
            default -> throw new IllegalArgumentException(
                    "Unsupported simulation action: " + action);
        }
        Map<String, Object> controlEvent = new LinkedHashMap<>();
        controlEvent.put("action", normalizedAction);
        controlEvent.put("simRunId", state.simRunId());
        controlEvent.put("running", state.running());
        controlEvent.put("speed", state.speed());
        controlEvent.put("rushHour", state.rushHour());
        controlEvent.put("activeEngineMode", state.activeEngineMode().name());
        dispatchService.logEvent(state.simRunId(), state.simClockMin(),
                "SIM_CONTROL", null, null, controlEvent);
        liveWebSocketHandler.broadcast("sim_event", controlEvent);
        Map<String, Object> snapshot = getFullStateSnapshot();
        liveWebSocketHandler.broadcast("state_snapshot", snapshot);
        return snapshot;
    }

    public Map<String, Object> getFullStateSnapshot() {
        SimulationState current = state;
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("brandName", appProperties.getBrandName());
        snapshot.put("simRunId", current.simRunId());
        snapshot.put("running", current.running());
        snapshot.put("speed", current.speed());
        snapshot.put("rushHour", current.rushHour());
        snapshot.put("simClockMin", current.simClockMin());
        snapshot.put("activeEngineMode", current.activeEngineMode().name());
        snapshot.put("junctions", loadJunctions());
        snapshot.put("roads", loadRoads());
        snapshot.put("facilities", loadFacilities());
        snapshot.put("fleetUnits", loadFleetUnits());
        snapshot.put("requests", loadRequests(current.simClockMin()));
        snapshot.put("activeAssignments", loadActiveAssignments());
        snapshot.put("resourceHolds", loadActiveHolds());
        snapshot.put("simulationEvents", getRecentEvents(current.simRunId(), 100));
        return snapshot;
    }

    public Map<String, Object> getPublicCitySnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>(getFullStateSnapshot());
        snapshot.put("requests", List.of());
        snapshot.put("activeAssignments", List.of());
        snapshot.put("resourceHolds", List.of());
        snapshot.put("simulationEvents", List.of());
        Object fleetValue = snapshot.get("fleetUnits");
        if (fleetValue instanceof List<?> fleetUnits) {
            List<Map<String, Object>> safeUnits = new ArrayList<>();
            for (Object value : fleetUnits) {
                if (!(value instanceof Map<?, ?> unit)) continue;
                Map<String, Object> safeUnit = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : unit.entrySet()) {
                    if (!(entry.getKey() instanceof String key)
                            || Set.of("driverName", "driverPhone", "nurseName").contains(key)) {
                        continue;
                    }
                    safeUnit.put(key, entry.getValue());
                }
                safeUnits.add(safeUnit);
            }
            snapshot.put("fleetUnits", safeUnits);
        }
        return snapshot;
    }

    public Map<String, Object> getHospitalDeskSnapshot(Integer hospitalId) {
        Map<String, Object> snapshot = new LinkedHashMap<>(getFullStateSnapshot());
        if (hospitalId == null) return snapshot;

        List<Map<String, Object>> requests = mapList(snapshot.get("requests")).stream()
                .filter(request -> hospitalId.equals(integerValue(request.get("hospitalId"))))
                .toList();
        Set<Long> requestIds = requests.stream()
                .map(request -> longValue(request.get("requestId")))
                .filter(id -> id != null)
                .collect(java.util.stream.Collectors.toSet());
        snapshot.put("requests", requests);
        snapshot.put("activeAssignments", mapList(snapshot.get("activeAssignments")).stream()
                .filter(assignment -> requestIds.contains(longValue(assignment.get("requestId"))))
                .toList());
        snapshot.put("resourceHolds", mapList(snapshot.get("resourceHolds")).stream()
                .filter(hold -> requestIds.contains(longValue(hold.get("requestId"))))
                .toList());
        snapshot.put("simulationEvents", mapList(snapshot.get("simulationEvents")).stream()
                .filter(event -> requestIds.contains(longValue(event.get("requestId"))))
                .toList());
        return snapshot;
    }

    public List<Map<String, Object>> getReplayEvents(String simRunId) {
        if (simRunId == null || simRunId.isBlank()) {
            throw new IllegalArgumentException("Simulation run id is required");
        }
        return jdbcTemplate.query(
                "SELECT id, sim_run_id, sim_clock_min, event_type, request_id, unit_id, " +
                        "payload_json, created_at FROM simulation_events " +
                        "WHERE sim_run_id = ? ORDER BY sim_clock_min, id",
                (resultSet, rowNumber) -> eventMap(resultSet),
                simRunId);
    }

    public Map<String, Object> getTrackPayload(long requestId) {
        return jdbcTemplate.query(
                "SELECT dr.id, dr.request_type, dr.priority_tier, dr.status, dr.workflow_status, " +
                        "dr.origin_junction_id, " +
                        "dr.dest_facility_id, dr.created_at, dr.assigned_at, dr.pickup_at, dr.completed_at, " +
                        "dr.requested_at, dr.last_escalated_at, dr.accepted_at, dr.dispatched_at, " +
                    "dr.arriving_at, dr.arrived_at, dr.boarded_at, dr.hospital_arrived_at, dr.cancel_reason, dr.cancelled_at, " +
                        "dr.hospital_id, dr.hospital_name, dr.hospital_phone, dr.hospital_place_id, " +
                        "dr.hospital_source, dr.hospital_lat, dr.hospital_lng, dr.hospital_distance_km, " +
                        "dr.hospital_eta_seconds, dr.payment_status, dr.demo_fare_base_inr, " +
                        "dr.traffic_source, dr.traffic_delay_seconds, dr.no_traffic_eta_seconds, " +
                        "dr.traffic_level, dr.traffic_segments_json, dr.last_traffic_refresh_at, " +
                        "dr.extended_eta_flag, dr.sim_speed_multiplier, dr.leg2_traffic_source, " +
                        "dr.leg2_traffic_delay_seconds, dr.leg2_traffic_level, dr.leg2_traffic_segments_json, " +
                        "dr.demo_fare_per_km_inr, dr.demo_fare_total_inr, dr.payment_completed_at, dr.ambulance_id, " +
                        "dr.vehicle_number, dr.ambulance_type, dr.driver_name, dr.driver_phone, dr.nurse_name, " +
                        "dr.initial_eta_seconds, dr.remaining_eta_seconds, dr.estimated_arrival_at, " +
                        "dr.distance_km, dr.remaining_distance_km, dr.ambulance_lat, dr.ambulance_lng, " +
                        "dr.route_progress, dr.route_coords_json, dr.client_session_id, " +
                        "dr.patient_lat, dr.patient_lng, dr.patient_accuracy_meters, " +
                        "dr.patient_display_name, dr.patient_contact_phone, dr.patient_blood_group, dr.patient_gate_note, " +
                        "da.id AS assignment_id, da.unit_id, u.call_sign, da.source_facility_id, " +
                        "da.target_facility_id, da.leg1_path_json, da.leg2_path_json, " +
                        "da.planned_eta_mins, da.cost_breakdown_json FROM dispatch_requests dr " +
                        "LEFT JOIN dispatch_assignments da ON da.id = (SELECT MAX(last_assignment.id) " +
                        "FROM dispatch_assignments last_assignment WHERE last_assignment.request_id = dr.id) " +
                        "LEFT JOIN fleet_units u ON u.id = da.unit_id WHERE dr.id = ?",
                resultSet -> {
                    if (!resultSet.next()) {
                        return Map.of();
                    }
                    Map<String, Object> payload = new LinkedHashMap<>();
                    String workflowStatus = resultSet.getString("workflow_status");
                    payload.put("requestId", resultSet.getLong("id"));
                    payload.put("requestType", resultSet.getString("request_type"));
                    payload.put("priorityTier", resultSet.getString("priority_tier"));
                    payload.put("status", workflowStatus == null
                            ? resultSet.getString("status") : workflowStatus);
                    payload.put("workflowStatus", workflowStatus);
                    payload.put("legacyStatus", resultSet.getString("status"));
                    payload.put("originJunctionId", resultSet.getInt("origin_junction_id"));
                    payload.put("destinationFacilityId", nullableInteger(resultSet, "dest_facility_id"));
                    payload.put("createdAt", timestampString(resultSet, "created_at"));
                    payload.put("requestedAt", timestampString(resultSet, "requested_at"));
                    payload.put("lastEscalatedAt", timestampString(resultSet, "last_escalated_at"));
                    payload.put("assignedAt", timestampString(resultSet, "assigned_at"));
                    payload.put("pickupAt", timestampString(resultSet, "pickup_at"));
                    payload.put("completedAt", timestampString(resultSet, "completed_at"));
                    payload.put("acceptedAt", timestampString(resultSet, "accepted_at"));
                    payload.put("dispatchedAt", timestampString(resultSet, "dispatched_at"));
                    payload.put("arrivingAt", timestampString(resultSet, "arriving_at"));
                    payload.put("arrivedAt", timestampString(resultSet, "arrived_at"));
                    payload.put("boardedAt", timestampString(resultSet, "boarded_at"));
                    payload.put("hospitalArrivedAt", timestampString(resultSet, "hospital_arrived_at"));
                    payload.put("cancelReason", resultSet.getString("cancel_reason"));
                    payload.put("cancelledAt", timestampString(resultSet, "cancelled_at"));
                    payload.put("hospitalId", nullableInteger(resultSet, "hospital_id"));
                    payload.put("hospitalName", resultSet.getString("hospital_name"));
                    payload.put("hospitalPhone", resultSet.getString("hospital_phone"));
                    payload.put("hospitalPlaceId", resultSet.getString("hospital_place_id"));
                    payload.put("hospitalSource", resultSet.getString("hospital_source"));
                    payload.put("hospitalLat", nullableDouble(resultSet, "hospital_lat"));
                    payload.put("hospitalLng", nullableDouble(resultSet, "hospital_lng"));
                    payload.put("hospitalDistanceKm", nullableDouble(resultSet, "hospital_distance_km"));
                    payload.put("hospitalEtaSeconds", nullableInteger(resultSet, "hospital_eta_seconds"));
                    payload.put("trafficSource", resultSet.getString("traffic_source"));
                    payload.put("trafficDelaySeconds", nullableInteger(resultSet, "traffic_delay_seconds"));
                    payload.put("noTrafficEtaSeconds", nullableInteger(resultSet, "no_traffic_eta_seconds"));
                    payload.put("trafficLevel", resultSet.getString("traffic_level"));
                    payload.put("trafficSegments", readJsonValue(resultSet.getString("traffic_segments_json")));
                    payload.put("lastTrafficRefreshAt", timestampString(resultSet, "last_traffic_refresh_at"));
                    payload.put("extendedEtaFlag", resultSet.getBoolean("extended_eta_flag"));
                    payload.put("simSpeedMultiplier", resultSet.getDouble("sim_speed_multiplier"));
                    payload.put("leg2TrafficSource", resultSet.getString("leg2_traffic_source"));
                    payload.put("leg2TrafficDelaySeconds", nullableInteger(resultSet, "leg2_traffic_delay_seconds"));
                    payload.put("leg2TrafficLevel", resultSet.getString("leg2_traffic_level"));
                    payload.put("leg2TrafficSegments",
                            readJsonValue(resultSet.getString("leg2_traffic_segments_json")));
                    payload.put("paymentStatus", resultSet.getString("payment_status"));
                    payload.put("demoFareBaseInr", nullableInteger(resultSet, "demo_fare_base_inr"));
                    payload.put("demoFarePerKmInr", nullableInteger(resultSet, "demo_fare_per_km_inr"));
                    payload.put("demoFareTotalInr", nullableInteger(resultSet, "demo_fare_total_inr"));
                    payload.put("paymentCompletedAt", timestampString(resultSet, "payment_completed_at"));
                    payload.put("ambulanceId", nullableInteger(resultSet, "ambulance_id"));
                    payload.put("vehicleNumber", resultSet.getString("vehicle_number"));
                    payload.put("ambulanceType", resultSet.getString("ambulance_type"));
                    payload.put("driverName", resultSet.getString("driver_name"));
                    payload.put("driverPhone", resultSet.getString("driver_phone"));
                    payload.put("nurseName", resultSet.getString("nurse_name"));
                    payload.put("initialEtaSeconds", nullableInteger(resultSet, "initial_eta_seconds"));
                    payload.put("remainingEtaSeconds", nullableInteger(resultSet, "remaining_eta_seconds"));
                    payload.put("estimatedArrivalAt", timestampString(resultSet, "estimated_arrival_at"));
                    payload.put("distanceKm", nullableDouble(resultSet, "distance_km"));
                    payload.put("remainingDistanceKm", nullableDouble(resultSet, "remaining_distance_km"));
                    payload.put("ambulanceLat", nullableDouble(resultSet, "ambulance_lat"));
                    payload.put("ambulanceLng", nullableDouble(resultSet, "ambulance_lng"));
                    payload.put("routeProgress", resultSet.getDouble("route_progress"));
                    payload.put("routeCoords", readJsonValue(resultSet.getString("route_coords_json")));
                    payload.put("clientSessionId", resultSet.getString("client_session_id"));
                    payload.put("patientLat", nullableDouble(resultSet, "patient_lat"));
                    payload.put("patientLng", nullableDouble(resultSet, "patient_lng"));
                    payload.put("patientAccuracyMeters", nullableDouble(resultSet, "patient_accuracy_meters"));
                    payload.put("patientDisplayName", resultSet.getString("patient_display_name"));
                    payload.put("patientContactPhone", resultSet.getString("patient_contact_phone"));
                    payload.put("patientBloodGroup", resultSet.getString("patient_blood_group"));
                    payload.put("patientGateNote", resultSet.getString("patient_gate_note"));
                    payload.put("assignmentId", nullableLong(resultSet, "assignment_id"));
                    payload.put("unitId", nullableInteger(resultSet, "unit_id"));
                    payload.put("callSign", resultSet.getString("call_sign"));
                    payload.put("sourceFacilityId", nullableInteger(resultSet, "source_facility_id"));
                    payload.put("targetFacilityId", nullableInteger(resultSet, "target_facility_id"));
                    payload.put("leg1", readRoute(resultSet.getString("leg1_path_json")));
                    payload.put("leg2", readRoute(resultSet.getString("leg2_path_json")));
                    payload.put("plannedEtaMins", nullableDouble(resultSet, "planned_eta_mins"));
                    payload.put("costBreakdown", readJsonMap(resultSet.getString("cost_breakdown_json")));
                    return payload;
                },
                requestId);
    }

    public List<Map<String, Object>> getHospitalDeskRequests() {
        return getHospitalDeskRequests(null);
    }

    public List<Map<String, Object>> getHospitalDeskRequests(Integer hospitalId) {
        String sql = "SELECT id FROM dispatch_requests WHERE workflow_status IN " +
                "('REQUESTED', 'ESCALATED', 'ACCEPTED', 'DISPATCHED', 'ARRIVING', 'ARRIVED', 'EN_ROUTE_TO_HOSPITAL', 'HOSPITAL_ARRIVED') " +
                "OR (workflow_status = 'COMPLETED' AND completed_at >= " +
                "DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 DAY)) ";
        List<Long> requestIds;
        if (hospitalId == null) {
            requestIds = jdbcTemplate.query(
                    sql + "ORDER BY CASE workflow_status WHEN 'REQUESTED' THEN 0 WHEN 'ESCALATED' THEN 1 " +
                            "WHEN 'ACCEPTED' THEN 2 WHEN 'DISPATCHED' THEN 3 WHEN 'ARRIVING' THEN 4 WHEN 'ARRIVED' THEN 5 " +
                            "WHEN 'EN_ROUTE_TO_HOSPITAL' THEN 6 WHEN 'HOSPITAL_ARRIVED' THEN 7 ELSE 8 END, requested_at, id LIMIT 100",
                    (resultSet, rowNumber) -> resultSet.getLong("id"));
        } else {
            requestIds = jdbcTemplate.query(
                    "SELECT id FROM dispatch_requests WHERE hospital_id = ? AND " +
                            "(workflow_status IN ('REQUESTED', 'ESCALATED', 'ACCEPTED', 'DISPATCHED', 'ARRIVING', 'ARRIVED', 'EN_ROUTE_TO_HOSPITAL', 'HOSPITAL_ARRIVED') " +
                            "OR (workflow_status = 'COMPLETED' AND completed_at >= " +
                            "DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 DAY))) " +
                            "ORDER BY CASE workflow_status WHEN 'REQUESTED' THEN 0 WHEN 'ESCALATED' THEN 1 " +
                            "WHEN 'ACCEPTED' THEN 2 WHEN 'DISPATCHED' THEN 3 WHEN 'ARRIVING' THEN 4 WHEN 'ARRIVED' THEN 5 " +
                            "WHEN 'EN_ROUTE_TO_HOSPITAL' THEN 6 WHEN 'HOSPITAL_ARRIVED' THEN 7 ELSE 8 END, requested_at, id LIMIT 100",
                    (resultSet, rowNumber) -> resultSet.getLong("id"), hospitalId);
        }
        return requestIds.stream().map(this::getTrackPayload).toList();
    }

    public Map<String, Object> getDispatchUpdatePayload(long requestId) {
        Map<String, Object> payload = new LinkedHashMap<>(getTrackPayload(requestId));
        jdbcTemplate.query(
                "SELECT patient_user_id, guest_session_id FROM dispatch_requests WHERE id = ?",
                resultSet -> {
                    if (resultSet.next()) {
                        Object userId = resultSet.getObject("patient_user_id");
                        payload.put("_ownerUserId", userId == null ? null : ((Number) userId).longValue());
                        payload.put("_ownerGuestSessionId", resultSet.getString("guest_session_id"));
                    }
                    return null;
                },
                requestId);
        return payload;
    }

    public List<Map<String, Object>> getPatientHistory(long patientUserId) {
        List<Long> requestIds = jdbcTemplate.query(
                "SELECT id FROM dispatch_requests WHERE patient_user_id = ? ORDER BY created_at DESC, id DESC LIMIT 100",
                (resultSet, rowNumber) -> resultSet.getLong("id"),
                patientUserId);
        return requestIds.stream().map(this::getTrackPayload).toList();
    }

    public Map<String, Object> getActiveDispatchForSession(
            String clientSessionId, Long patientUserId, String guestSessionId) {
        if (patientUserId == null && (guestSessionId == null || guestSessionId.isBlank())) {
            return Map.of();
        }
        Long requestId;
        if (patientUserId != null) {
            requestId = jdbcTemplate.query(
                    "SELECT id FROM dispatch_requests WHERE patient_user_id = ? AND client_session_id = ? " +
                            "AND workflow_status IS NOT NULL AND (workflow_status <> 'CANCELLED' OR " +
                            "cancelled_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE)) " +
                            "ORDER BY id DESC LIMIT 1",
                    resultSet -> resultSet.next() ? resultSet.getLong("id") : null,
                    patientUserId, clientSessionId);
        } else {
            requestId = jdbcTemplate.query(
                    "SELECT id FROM dispatch_requests WHERE guest_session_id = ? " +
                            "AND client_session_id = ? AND workflow_status IS NOT NULL " +
                            "AND (workflow_status <> 'CANCELLED' OR cancelled_at >= " +
                            "DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 15 MINUTE)) ORDER BY id DESC LIMIT 1",
                    resultSet -> resultSet.next() ? resultSet.getLong("id") : null,
                    guestSessionId, clientSessionId);
        }
        return requestId == null ? Map.of() : getTrackPayload(requestId);
    }

    public Map<String, Object> getDispatchOwner(long requestId) {
        return jdbcTemplate.query(
                "SELECT patient_user_id, guest_session_id FROM dispatch_requests WHERE id = ?",
                resultSet -> {
                    if (!resultSet.next()) return Map.of();
                    Map<String, Object> owner = new LinkedHashMap<>();
                    owner.put("patientUserId", resultSet.getObject("patient_user_id"));
                    owner.put("guestSessionId", resultSet.getString("guest_session_id"));
                    return owner;
                },
                requestId);
    }

    public Map<String, Object> getActiveDispatchForSession(String clientSessionId) {
        List<Long> requestIds = jdbcTemplate.query(
                "SELECT id FROM dispatch_requests WHERE client_session_id = ? " +
                        "AND workflow_status IS NOT NULL AND workflow_status <> 'CANCELLED' " +
                        "ORDER BY id DESC LIMIT 1",
                (resultSet, rowNumber) -> resultSet.getLong("id"),
                clientSessionId);
        return requestIds.isEmpty() ? Map.of() : getTrackPayload(requestIds.get(0));
    }

    public String exportRun(String simRunId, String format) {
        if (simRunId == null || simRunId.isBlank()) {
            throw new IllegalArgumentException("Simulation run id is required");
        }
        List<Map<String, Object>> events = getReplayEvents(simRunId);
        if ("json".equalsIgnoreCase(format)) {
            return objectMapper.writeValueAsString(Map.of("simRunId", simRunId, "events", events));
        }
        if (!"csv".equalsIgnoreCase(format)) {
            throw new IllegalArgumentException("Export format must be json or csv");
        }
        StringBuilder csv = new StringBuilder(
                "id,simRunId,simClockMin,eventType,requestId,unitId,payload,createdAt\r\n");
        for (Map<String, Object> event : events) {
            csv.append(csvField(event.get("id"))).append(',')
                    .append(csvField(event.get("simRunId"))).append(',')
                    .append(csvField(event.get("simClockMin"))).append(',')
                    .append(csvField(event.get("eventType"))).append(',')
                    .append(csvField(event.get("requestId"))).append(',')
                    .append(csvField(event.get("unitId"))).append(',')
                    .append(csvField(objectMapper.writeValueAsString(event.get("payload")))).append(',')
                    .append(csvField(event.get("createdAt"))).append("\r\n");
        }
        return csv.toString();
    }

    public String getSimRunId() {
        return state.simRunId();
    }

    public double getSimClockMin() {
        return state.simClockMin();
    }

    public Enums.EngineMode getActiveEngineMode() {
        return state.activeEngineMode();
    }

    public GraphRouterService.GraphSnapshot getGraphSnapshot() {
        return graphRouterService.getCurrentGraphSnapshot();
    }

    private void runTickSafely() {
        try {
            escalateWaitingHospitalRequests();
            progressHospitalDispatches();
            if (state.running()) {
                runTick();
            }
        } catch (RuntimeException exception) {
            LOGGER.log(System.Logger.Level.ERROR,
                    "Dispatch or simulation tick failed for run {0}: {1}",
                    state.simRunId(), exception.getMessage());
        }
    }

    private void escalateWaitingHospitalRequests() {
        List<WaitingHospitalRequest> dueRequests = jdbcTemplate.query(
                "SELECT id, workflow_status FROM dispatch_requests " +
                        "WHERE workflow_status IN ('REQUESTED', 'ESCALATED') " +
                        "AND COALESCE(last_escalated_at, requested_at) <= " +
                        "DATE_SUB(UTC_TIMESTAMP(3), INTERVAL " +
                        appProperties.getHospitalResponseTimeoutSeconds() + " SECOND) ORDER BY id",
                (resultSet, rowNumber) -> new WaitingHospitalRequest(
                        resultSet.getLong("id"), resultSet.getString("workflow_status")));
        boolean changed = false;
        for (WaitingHospitalRequest request : dueRequests) {
            String nextStatus = "REQUESTED".equals(request.workflowStatus())
                    ? dispatchService.escalateHospitalRequest(
                            request.requestId(), state.simRunId(), state.simClockMin())
                    : dispatchService.handoffEscalatedRequestToControlRoom(
                            request.requestId(), state.simRunId(), state.simClockMin());
            if (!request.workflowStatus().equals(nextStatus)) {
                changed = true;
                liveWebSocketHandler.broadcast(
                        "dispatch_update", getTrackPayload(request.requestId()));
            }
        }
        if (changed) {
            liveWebSocketHandler.broadcast("state_snapshot", getFullStateSnapshot());
        }
    }

    private void progressHospitalDispatches() {
        List<HospitalProgress> active = jdbcTemplate.query(
                "SELECT id, workflow_status, accepted_at, dispatched_at, initial_eta_seconds, " +
                        "arrived_at, hospital_arrived_at, " +
                        "sim_speed_multiplier, traffic_segments_json, distance_km, route_coords_json, " +
                        "hospital_name, patient_lat, patient_lng, hospital_lat, hospital_lng, " +
                        "hospital_distance_km, dest_facility_id " +
                        "FROM dispatch_requests " +
                        "WHERE workflow_status IN ('ACCEPTED', 'DISPATCHED', 'ARRIVING', 'ARRIVED', " +
                        "'EN_ROUTE_TO_HOSPITAL', 'HOSPITAL_ARRIVED') " +
                        "ORDER BY id",
                (resultSet, rowNumber) -> new HospitalProgress(
                        resultSet.getLong("id"),
                        resultSet.getString("workflow_status"),
                        resultSet.getTimestamp("accepted_at"),
                        resultSet.getTimestamp("dispatched_at"),
                        resultSet.getTimestamp("arrived_at"),
                        resultSet.getTimestamp("hospital_arrived_at"),
                        resultSet.getInt("initial_eta_seconds"),
                        resultSet.getDouble("sim_speed_multiplier"),
                        resultSet.getString("traffic_segments_json"),
                        nullableDouble(resultSet, "distance_km"),
                        readJsonCoordinates(resultSet.getString("route_coords_json")),
                        resultSet.getString("hospital_name"),
                        nullableDouble(resultSet, "patient_lat"),
                        nullableDouble(resultSet, "patient_lng"),
                        nullableDouble(resultSet, "hospital_lat"),
                        nullableDouble(resultSet, "hospital_lng"),
                        nullableDouble(resultSet, "hospital_distance_km"),
                        nullableInteger(resultSet, "dest_facility_id")));
        Instant now = Instant.now();
        boolean snapshotChanged = false;
        for (HospitalProgress dispatch : active) {
            if ("ARRIVED".equals(dispatch.workflowStatus())) {
                if (dispatch.arrivedAt() != null && Duration.between(dispatch.arrivedAt().toInstant(), now).toSeconds() >= 18) {
                    try {
                        dispatchService.advanceHospitalRequest(dispatch.requestId(), "EN_ROUTE_TO_HOSPITAL");
                        liveWebSocketHandler.broadcast("dispatch_update", getDispatchUpdatePayload(dispatch.requestId()));
                        snapshotChanged = true;
                    } catch (IllegalStateException raceWithDeskOverride) {
                        // A Hospital Desk override may have advanced the same request first.
                    }
                }
                continue;
            }
            if ("HOSPITAL_ARRIVED".equals(dispatch.workflowStatus())) {
                if (dispatch.hospitalArrivedAt() != null && Duration.between(dispatch.hospitalArrivedAt().toInstant(), now).toSeconds() >= 13) {
                    try {
                        dispatchService.advanceHospitalRequest(dispatch.requestId(), "COMPLETED");
                        liveWebSocketHandler.broadcast("dispatch_update", getDispatchUpdatePayload(dispatch.requestId()));
                        snapshotChanged = true;
                    } catch (IllegalStateException raceWithDeskOverride) {
                        // A Hospital Desk may confirm handover before the demo dwell completes.
                    }
                }
                continue;
            }
            if ("EN_ROUTE_TO_HOSPITAL".equals(dispatch.workflowStatus())
                    && (dispatch.hospitalLat() == null || dispatch.hospitalLng() == null)) continue;
            if (dispatch.route().size() < 2 || dispatch.patientLat() == null || dispatch.patientLng() == null) {
                continue;
            }
            Timestamp start = dispatch.dispatchedAt() == null
                    ? dispatch.acceptedAt() : dispatch.dispatchedAt();
            if (start == null) {
                continue;
            }
            double elapsedSeconds = Math.max(0.0, Duration.between(start.toInstant(), now).toMillis() / 1000.0);
            double durationSeconds = Math.max(300.0, dispatch.initialEtaSeconds() > 0
                    ? dispatch.initialEtaSeconds() : appProperties.getDemoDriveDurationSeconds());
            double speedMultiplier = dispatch.simSpeedMultiplier() > 0
                    ? dispatch.simSpeedMultiplier() : 1.0;
            double mobilizationSeconds = 8.0;
            if (dispatch.dispatchedAt() == null && elapsedSeconds < mobilizationSeconds) continue;
            double travelElapsedSeconds = dispatch.dispatchedAt() == null
                    ? 0.0 : elapsedSeconds;
            double progress = simulatedProgress(durationSeconds,
                    travelElapsedSeconds, speedMultiplier);
            double distanceKm = dispatch.distanceKm() == null ? 0.0 : dispatch.distanceKm();
            double fallbackSpeedKmh = durationSeconds > 0
                    ? distanceKm / durationSeconds * 3600.0 : 0.0;
            double[] position = interpolateTrafficRoute(
                    dispatch.route(), progress, readTrafficSegments(dispatch.trafficSegmentsJson()),
                    fallbackSpeedKmh);
            boolean legTwo = "EN_ROUTE_TO_HOSPITAL".equals(dispatch.workflowStatus());
            double targetLat = legTwo ? dispatch.hospitalLat() : dispatch.patientLat();
            double targetLng = legTwo ? dispatch.hospitalLng() : dispatch.patientLng();
            boolean atTarget = progress >= 1.0 || withinArrivalGeofence(
                    position[1], position[0], targetLat, targetLng, appProperties.getArrivalGeofenceMeters());
            if (atTarget) {
                String movedStatus = dispatchService.recordHospitalVehicleLocation(
                        dispatch.requestId(), targetLat, targetLng, 0.0, true);
                if (!dispatch.workflowStatus().equals(movedStatus)) {
                    dispatchService.logEvent(state.simRunId(), state.simClockMin(),
                            "HOSPITAL_DISPATCH_" + movedStatus, dispatch.requestId(), null,
                            Map.of("workflowStatus", movedStatus, "remainingEtaSeconds", 0));
                }
                liveWebSocketHandler.broadcast("dispatch_update", getDispatchUpdatePayload(dispatch.requestId()));
                snapshotChanged = true;
                continue;
            }
            int remainingSeconds = atTarget ? 0
                    : (int) Math.ceil(Math.max(0, durationSeconds * (1.0 - progress) / speedMultiplier));
            double remainingKm = atTarget ? 0.0 : Math.max(0.0, distanceKm * (1.0 - progress));
            double[] markerPosition = position;
            String nextStatus = legTwo ? "EN_ROUTE_TO_HOSPITAL"
                    : progress >= 0.75 || "ARRIVING".equals(dispatch.workflowStatus()) ? "ARRIVING" : "DISPATCHED";
            Timestamp estimatedArrival = Timestamp.from(now.plusSeconds(remainingSeconds));
            Integer updated = transactionTemplate.execute(transactionStatus -> {
                HospitalProgressLock locked = jdbcTemplate.query(
                        "SELECT workflow_status, ambulance_id, origin_junction_id, hospital_source, dest_facility_id " +
                                "FROM dispatch_requests WHERE id = ? ORDER BY id FOR UPDATE",
                        resultSet -> resultSet.next()
                                ? new HospitalProgressLock(resultSet.getString("workflow_status"),
                                nullableInteger(resultSet, "ambulance_id"),
                                resultSet.getInt("origin_junction_id"),
                                resultSet.getString("hospital_source"),
                                nullableInteger(resultSet, "dest_facility_id"))
                                : null,
                        dispatch.requestId());
                if (locked == null || !Set.of("ACCEPTED", "DISPATCHED", "ARRIVING", "EN_ROUTE_TO_HOSPITAL").contains(locked.workflowStatus())
                        || !locked.workflowStatus().equals(dispatch.workflowStatus())) {
                    return 0;
                }
                if ("COMPLETED".equals(nextStatus) && locked.ambulanceId() != null) {
                    List<Integer> lockedUnit = jdbcTemplate.query(
                            "SELECT id FROM fleet_units WHERE id = ? ORDER BY id FOR UPDATE",
                            (resultSet, rowNumber) -> resultSet.getInt("id"),
                            locked.ambulanceId());
                    if (lockedUnit.isEmpty()) {
                        transactionStatus.setRollbackOnly();
                        return 0;
                    }
                }
                int changed = jdbcTemplate.update(
                        "UPDATE dispatch_requests SET workflow_status = ?, " +
                                "dispatched_at = COALESCE(dispatched_at, ?), " +
                                "arriving_at = CASE WHEN ? = 'ARRIVING' THEN COALESCE(arriving_at, ?) " +
                                "ELSE arriving_at END, arrived_at = CASE WHEN ? = 'ARRIVED' " +
                                "THEN COALESCE(arrived_at, ?) ELSE arrived_at END, " +
                                "completed_at = CASE WHEN ? = 'COMPLETED' THEN COALESCE(completed_at, ?) ELSE completed_at END, " +
                                "hospital_arrived_at = CASE WHEN ? = 'HOSPITAL_ARRIVED' THEN COALESCE(hospital_arrived_at, ?) ELSE hospital_arrived_at END, " +
                                "status = CASE WHEN ? = 'ARRIVED' THEN 'ARRIVED' WHEN ? = 'HOSPITAL_ARRIVED' THEN 'HOSPITAL_ARRIVED' " +
                                "WHEN ? = 'COMPLETED' THEN 'COMPLETED' ELSE status END, " +
                                "route_progress = ?, remaining_eta_seconds = ?, estimated_arrival_at = ?, " +
                                "remaining_distance_km = ?, ambulance_lat = ?, ambulance_lng = ? " +
                                "WHERE id = ? AND workflow_status IN ('ACCEPTED', 'DISPATCHED', 'ARRIVING', 'EN_ROUTE_TO_HOSPITAL')",
                        nextStatus, Timestamp.from(now), nextStatus, Timestamp.from(now), nextStatus, Timestamp.from(now),
                        nextStatus, Timestamp.from(now), nextStatus, Timestamp.from(now), nextStatus, nextStatus, nextStatus,
                        progress, remainingSeconds, estimatedArrival, remainingKm,
                        markerPosition[1], markerPosition[0], dispatch.requestId());
                return changed;
            });
            if (updated != 1) {
                continue;
            }
            snapshotChanged = true;
            if (!dispatch.workflowStatus().equals(nextStatus)) {
                dispatchService.logEvent(state.simRunId(), state.simClockMin(),
                        "HOSPITAL_DISPATCH_" + nextStatus, dispatch.requestId(), null,
                        Map.of("workflowStatus", nextStatus, "remainingEtaSeconds", remainingSeconds));
            }
            liveWebSocketHandler.broadcast("dispatch_update", getDispatchUpdatePayload(dispatch.requestId()));
        }
        if (snapshotChanged) {
            liveWebSocketHandler.broadcast("state_snapshot", getFullStateSnapshot());
        }
    }

    private synchronized void runTick() {
        if (!state.running()) {
            return;
        }
        state = state.withClock(state.simClockMin() + state.speed());
        long tick = tickCount.incrementAndGet();

        int expired = dispatchService.expireStaleHolds(Instant.now());
        if (expired > 0) {
            publishEvent("HOLDS_EXPIRED", null, null, Map.of("count", expired));
        }
        progressActiveRequests();
        if (tick % REBALANCE_INTERVAL_TICKS == 0) {
            checkIdleZoneRebalancing();
        }
        if (tick % SNAPSHOT_INTERVAL_TICKS == 0) {
            liveWebSocketHandler.broadcast("state_snapshot", getFullStateSnapshot());
        }
    }

    private void progressActiveRequests() {
        List<ActiveRequest> active = jdbcTemplate.query(
                "SELECT dr.id, dr.status, da.unit_id, da.target_facility_id, da.planned_eta_mins, " +
                        "da.leg1_path_json, da.leg2_path_json FROM dispatch_requests dr " +
                        "JOIN dispatch_assignments da ON da.id = (SELECT MAX(last_assignment.id) " +
                        "FROM dispatch_assignments last_assignment WHERE last_assignment.request_id = dr.id) " +
                        "WHERE dr.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST') ORDER BY dr.id",
                (resultSet, rowNumber) -> new ActiveRequest(
                        resultSet.getLong("id"),
                        resultSet.getString("status"),
                        resultSet.getInt("unit_id"),
                        nullableInteger(resultSet, "target_facility_id"),
                        resultSet.getDouble("planned_eta_mins"),
                        readRoute(resultSet.getString("leg1_path_json")),
                        readRoute(resultSet.getString("leg2_path_json"))));
        double chance = Math.min(0.9, 0.08 * state.speed());
        for (ActiveRequest request : active) {
            if (nextRandomDouble() >= chance) {
                continue;
            }
            if ("EN_ROUTE_PICKUP".equals(request.status())) {
                Integer changed = transactionTemplate.execute(status -> {
                    int updated = jdbcTemplate.update(
                            "UPDATE dispatch_requests SET status = 'EN_ROUTE_DEST', " +
                                    "pickup_at = COALESCE(pickup_at, NOW(3)) " +
                                    "WHERE id = ? AND status = 'EN_ROUTE_PICKUP'",
                            request.requestId());
                    if (updated == 1) {
                        jdbcTemplate.update(
                                "UPDATE fleet_units SET status = 'EN_ROUTE_DEST' WHERE id = ?",
                                request.unitId());
                    }
                    return updated;
                });
                if (changed != null && changed == 1) {
                    publishEvent("PICKUP_COMPLETED", request.requestId(), request.unitId(),
                            Map.of("status", "EN_ROUTE_DEST"));
                }
            } else if ("EN_ROUTE_DEST".equals(request.status())) {
                Integer changed = transactionTemplate.execute(status -> {
                    int updated = jdbcTemplate.update(
                            "UPDATE dispatch_requests SET status = 'COMPLETED', completed_at = NOW(3) " +
                                    "WHERE id = ? AND status = 'EN_ROUTE_DEST'",
                            request.requestId());
                    if (updated == 1) {
                        jdbcTemplate.update(
                                "UPDATE fleet_units SET status = 'IDLE', current_junction_id = " +
                                        "COALESCE((SELECT junction_id FROM facilities WHERE id = ?), current_junction_id) " +
                                        "WHERE id = ?",
                                request.targetFacilityId(), request.unitId());
                        jdbcTemplate.update(
                                "UPDATE dispatch_assignments SET actual_mins = COALESCE(actual_mins, ?) " +
                                        "WHERE id = (SELECT latest.id FROM (SELECT id FROM dispatch_assignments " +
                                        "WHERE request_id = ? ORDER BY id DESC LIMIT 1) latest)",
                                request.plannedEtaMins(), request.requestId());
                        dispatchService.consumeHoldsForRequest(request.requestId());
                    }
                    return updated;
                });
                if (changed != null && changed == 1) {
                    graphRouterService.releaseActiveEdges(routeEdges(request));
                    publishEvent("REQUEST_COMPLETED", request.requestId(), request.unitId(),
                            Map.of("status", "COMPLETED", "actualMins", request.plannedEtaMins()));
                }
            }
        }
    }

    private void checkIdleZoneRebalancing() {
        List<com.medroute.model.DispatchModels.RebalanceMove> moves =
                logisticsService.planIdleZoneRebalancing(state.activeEngineMode());
        publishEvent("REBALANCE_CHECKED", null, null, Map.of("plannedMoves", moves));
    }

    private void applyRushHour(boolean enabled) {
        List<GraphRouterService.EdgeSnapshot> roads = graphRouterService.getCurrentGraphSnapshot()
                .edgesById().values().stream()
                .filter(road -> {
                    String type = road.roadType().toLowerCase();
                    String name = road.name().toLowerCase();
                    return type.contains("arterial") || type.contains("primary") || name.contains("central");
                })
                .sorted(Comparator.comparingInt(GraphRouterService.EdgeSnapshot::id))
                .toList();
        for (GraphRouterService.EdgeSnapshot road : roads) {
            double base = rushHourBaseMultipliers.computeIfAbsent(road.id(), ignored ->
                    enabled ? road.trafficMultiplier() : road.trafficMultiplier() / RUSH_HOUR_MULTIPLIER);
            double multiplier = enabled ? base * RUSH_HOUR_MULTIPLIER : base;
            List<RerouteAlert> alerts = dispatchService.handleRoadUpdate(
                    road.id(), road.isBlocked(), multiplier, state.simRunId(), state.simClockMin());
            alerts.forEach(alert -> liveWebSocketHandler.broadcast("reroute_alert", alert));
        }
        if (!enabled) {
            rushHourBaseMultipliers.clear();
        }
        publishEvent("RUSH_HOUR_CHANGED", null, null, Map.of("rushHour", enabled));
        liveWebSocketHandler.broadcast("state_snapshot", getFullStateSnapshot());
    }

    private void triggerChaosMode() {
        List<GraphRouterService.EdgeSnapshot> roadCandidates = graphRouterService.getCurrentGraphSnapshot()
                .edgesById().values().stream()
                .filter(edge -> edge.roadType().toLowerCase().contains("highway")
                        || edge.roadType().toLowerCase().contains("primary")
                        || edge.name().toLowerCase().contains("central"))
                .sorted(Comparator.comparingInt(GraphRouterService.EdgeSnapshot::id))
                .toList();
        if (roadCandidates.isEmpty()) {
            throw new IllegalStateException("No highway or central road is available for chaos mode");
        }
        int crashJunctionId = roadCandidates.get(nextRandomInt(roadCandidates.size())).fromId();
        List<DispatchOutcome> calls = new ArrayList<>();
        CountDownLatch ready = new CountDownLatch(6);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(6);
        List<Future<DispatchOutcome>> futures = new ArrayList<>();
        for (int index = 0; index < 6; index++) {
            Enums.PriorityTier tier = index < 3 ? Enums.PriorityTier.P1 : Enums.PriorityTier.P2;
            CreateRequestCommand command = new CreateRequestCommand(
                    "chaos-" + state.simRunId() + "-" + UUID.randomUUID(),
                    Enums.RequestType.EMERGENCY,
                    tier,
                    crashJunctionId,
                    null,
                    Enums.UnitClass.ALS_AMB.name(),
                    tier == Enums.PriorityTier.P1 ? "ICU_BED" : "GENERAL_BED",
                    null,
                    false,
                    state.activeEngineMode(),
                    state.simRunId(),
                    state.simClockMin());
            futures.add(executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Chaos request start latch timed out");
                }
                return dispatchService.createAndDispatchRequest(command, Set.of());
            }));
        }
        try {
            if (!ready.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Chaos requests did not reach the start latch");
            }
            start.countDown();
            for (Future<DispatchOutcome> future : futures) {
                DispatchOutcome outcome = future.get(60, TimeUnit.SECONDS);
                calls.add(outcome);
                liveWebSocketHandler.broadcast("sim_event", outcome);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Chaos mode was interrupted", exception);
        } catch (ExecutionException exception) {
            throw new IllegalStateException("A chaos request failed", exception.getCause());
        } catch (java.util.concurrent.TimeoutException exception) {
            throw new IllegalStateException("Chaos request batch timed out", exception);
        } finally {
            start.countDown();
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    LOGGER.log(System.Logger.Level.WARNING, "Chaos request workers did not stop promptly");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                LOGGER.log(System.Logger.Level.WARNING, "Interrupted while stopping chaos request workers");
            }
        }
        Integer busiestHospital = jdbcTemplate.query(
                "SELECT f.id FROM facilities f JOIN hospital_capacity hc ON hc.facility_id = f.id " +
                        "WHERE f.facility_type = 'HOSPITAL' ORDER BY " +
                        "(SELECT COUNT(*) FROM dispatch_assignments da JOIN dispatch_requests dr " +
                        "ON dr.id = da.request_id WHERE da.target_facility_id = f.id " +
                        "AND dr.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST')) DESC, f.id LIMIT 1",
                resultSet -> resultSet.next() ? resultSet.getInt("id") : null);
        List<RerouteAlert> alerts = busiestHospital == null
                ? List.of()
                : dispatchService.handleHospitalCapacityChange(
                        busiestHospital, 0, null, false, state.simRunId(), state.simClockMin());
        alerts.forEach(alert -> liveWebSocketHandler.broadcast("reroute_alert", alert));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("crashJunctionId", crashJunctionId);
        payload.put("requestOutcomes", calls);
        payload.put("hospitalId", busiestHospital);
        payload.put("rerouteAlerts", alerts);
        publishEvent("CHAOS_TRIGGERED", null, null, payload);
        liveWebSocketHandler.broadcast("state_snapshot", getFullStateSnapshot());
    }

    private void resetSimulation() {
        CityGraphData graph = readSeedGraph();
        transactionTemplate.executeWithoutResult(status -> {
            jdbcTemplate.update("DELETE FROM dispatch_assignments");
            jdbcTemplate.update("DELETE FROM resource_holds");
            jdbcTemplate.update("DELETE FROM simulation_events");
            jdbcTemplate.update("DELETE FROM dispatch_requests WHERE parent_request_id IS NOT NULL");
            jdbcTemplate.update("DELETE FROM dispatch_requests");
            jdbcTemplate.update("DELETE FROM supply_inventory");
            jdbcTemplate.update("DELETE FROM supply_hubs");
            jdbcTemplate.update("DELETE FROM hospital_capacity");
            jdbcTemplate.update("DELETE FROM facilities");
            jdbcTemplate.update("DELETE FROM fleet_units");
            jdbcTemplate.update("DELETE FROM roads");
            jdbcTemplate.update("DELETE FROM junctions");
            insertSeedGraph(graph);
        });
        clearActiveEdgeLoads();
        graphRouterService.reloadGraph();
        rushHourBaseMultipliers.clear();
        tickCount.set(0);
        state = new SimulationState(UUID.randomUUID().toString(), false, 1, false, 0.0,
                Enums.EngineMode.DIJKSTRA);
        publishEvent("SIM_RESET", null, null, Map.of("restored", true));
    }

    private void insertSeedGraph(CityGraphData graph) {
        jdbcTemplate.batchUpdate("INSERT INTO junctions (id, name, zone, lat, lng) VALUES (?, ?, ?, ?, ?)",
                graph.junctions().stream()
                        .map(junction -> new Object[]{junction.id(), junction.name(), junction.zone(),
                                junction.lat(), junction.lng()})
                        .toList());
        jdbcTemplate.batchUpdate(
                "INSERT INTO roads (id, from_id, to_id, name, road_type, distance_km, base_mins, " +
                        "traffic_multiplier, is_blocked, geometry_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                graph.roads().stream()
                        .map(road -> new Object[]{road.id(), road.fromId(), road.toId(), road.name(),
                                road.roadType(), road.distanceKm(), road.baseMins(), road.trafficMultiplier(),
                                road.isBlocked(), objectMapper.writeValueAsString(road.geometry())})
                        .toList());
        jdbcTemplate.batchUpdate(
                "INSERT INTO fleet_units (id, call_sign, unit_class, has_cold_chain, home_zone, " +
                        "current_junction_id, status) VALUES (?, ?, ?, ?, ?, ?, ?)",
                graph.fleetUnits().stream()
                        .map(unit -> new Object[]{unit.id(), unit.callSign(), unit.unitClass().name(),
                                unit.hasColdChain(), unit.homeZone(), unit.currentJunctionId(), unit.status().name()})
                        .toList());
        jdbcTemplate.batchUpdate(
                "INSERT INTO facilities (id, name, facility_type, zone, junction_id, phone, is_24x7, " +
                        "last_reported_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                graph.facilities().stream()
                        .map(facility -> new Object[]{facility.id(), facility.name(),
                                facility.facilityType().name(), facility.zone(), facility.junctionId(),
                                facility.phone(), facility.is24x7(), facility.lastReportedAt()})
                        .toList());
        jdbcTemplate.batchUpdate(
                "INSERT INTO hospital_capacity (facility_id, trauma_level, icu_beds, general_beds) " +
                        "VALUES (?, ?, ?, ?)",
                graph.hospitalCapacities().stream()
                        .map(capacity -> new Object[]{capacity.facilityId(), capacity.traumaLevel(),
                                capacity.icuBeds(), capacity.generalBeds()})
                        .toList());
        jdbcTemplate.batchUpdate(
                "INSERT INTO supply_hubs (facility_id, avg_prep_mins, has_cold_chain) VALUES (?, ?, ?)",
                graph.supplyHubs().stream()
                        .map(hub -> new Object[]{hub.facilityId(), hub.avgPrepMins(), hub.hasColdChain()})
                        .toList());
        jdbcTemplate.batchUpdate(
                "INSERT INTO supply_inventory (facility_id, item_code, item_category, qty_available) " +
                        "VALUES (?, ?, ?, ?)",
                graph.supplyInventory().stream()
                        .map(item -> new Object[]{item.facilityId(), item.itemCode(),
                                item.itemCategory().name(), item.qtyAvailable()})
                        .toList());
    }

    private CityGraphData readSeedGraph() {
        Path graphPath = Path.of(appProperties.getCityGraphPath());
        if (!Files.isRegularFile(graphPath) && Files.isDirectory(Path.of("backend"))) {
            graphPath = Path.of("backend").resolve(graphPath);
        }
        if (!Files.isRegularFile(graphPath)) {
            throw new IllegalStateException("City graph file does not exist: " + graphPath.toAbsolutePath());
        }
        try {
            return objectMapper.readValue(Files.readString(graphPath), CityGraphData.class);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("Could not read the city graph seed file", exception);
        }
    }

    private void clearActiveEdgeLoads() {
        for (Integer edgeId : graphRouterService.getCurrentGraphSnapshot().edgesById().keySet()) {
            int count = graphRouterService.getActiveUnitsOnEdge(edgeId);
            for (int index = 0; index < count; index++) {
                graphRouterService.releaseActiveEdges(List.of(edgeId));
            }
        }
    }

    private List<Map<String, Object>> loadJunctions() {
        return jdbcTemplate.query(
                "SELECT id, name, zone, lat, lng FROM junctions ORDER BY id",
                (resultSet, rowNumber) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", resultSet.getInt("id"));
                    row.put("name", resultSet.getString("name"));
                    row.put("zone", resultSet.getString("zone"));
                    row.put("lat", resultSet.getDouble("lat"));
                    row.put("lng", resultSet.getDouble("lng"));
                    return row;
                });
    }

    private List<Map<String, Object>> loadRoads() {
        return jdbcTemplate.query(
                "SELECT id, from_id, to_id, name, road_type, distance_km, base_mins, " +
                        "traffic_multiplier, is_blocked, geometry_json FROM roads ORDER BY id",
                (resultSet, rowNumber) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", resultSet.getInt("id"));
                    row.put("fromId", resultSet.getInt("from_id"));
                    row.put("toId", resultSet.getInt("to_id"));
                    row.put("name", resultSet.getString("name"));
                    row.put("roadType", resultSet.getString("road_type"));
                    row.put("distanceKm", resultSet.getDouble("distance_km"));
                    row.put("baseMins", resultSet.getDouble("base_mins"));
                    row.put("trafficMultiplier", resultSet.getDouble("traffic_multiplier"));
                    row.put("isBlocked", resultSet.getBoolean("is_blocked"));
                    row.put("geometry", readJsonValue(resultSet.getString("geometry_json")));
                    return row;
                });
    }

    private List<Map<String, Object>> loadFacilities() {
        List<Map<String, Object>> facilities = jdbcTemplate.query(
                "SELECT f.id, f.name, f.facility_type, f.zone, f.junction_id, f.phone, f.is_24x7, " +
                        "f.last_reported_at, hc.trauma_level, hc.icu_beds, hc.general_beds " +
                        "FROM facilities f LEFT JOIN hospital_capacity hc ON hc.facility_id = f.id " +
                        "ORDER BY f.id",
                (resultSet, rowNumber) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", resultSet.getInt("id"));
                    row.put("name", resultSet.getString("name"));
                    row.put("facilityType", resultSet.getString("facility_type"));
                    row.put("zone", resultSet.getString("zone"));
                    row.put("junctionId", resultSet.getInt("junction_id"));
                    row.put("phone", resultSet.getString("phone"));
                    row.put("is24x7", resultSet.getBoolean("is_24x7"));
                    row.put("lastReportedAt", timestampString(resultSet, "last_reported_at"));
                    row.put("isStale", isStale(resultSet.getTimestamp("last_reported_at")));
                    row.put("traumaLevel", nullableInteger(resultSet, "trauma_level"));
                    row.put("icuBeds", nullableInteger(resultSet, "icu_beds"));
                    row.put("generalBeds", nullableInteger(resultSet, "general_beds"));
                    return row;
                });
        Map<Integer, Map<String, Object>> byId = new HashMap<>();
        facilities.forEach(facility -> byId.put((Integer) facility.get("id"), facility));
        Map<Integer, List<Map<String, Object>>> inventoryByFacility = new HashMap<>();
        byId.keySet().forEach(facilityId -> inventoryByFacility.put(facilityId, new ArrayList<>()));
        jdbcTemplate.query(
                "SELECT facility_id, item_code, item_category, qty_available FROM supply_inventory " +
                        "ORDER BY facility_id, item_code",
                resultSet -> {
                    List<Map<String, Object>> inventory =
                            inventoryByFacility.get(resultSet.getInt("facility_id"));
                    if (inventory != null) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("itemCode", resultSet.getString("item_code"));
                        item.put("itemCategory", resultSet.getString("item_category"));
                        item.put("qtyAvailable", resultSet.getInt("qty_available"));
                        inventory.add(item);
                    }
                });
        facilities.forEach(facility -> {
            List<Map<String, Object>> inventory =
                    inventoryByFacility.get((Integer) facility.get("id"));
            int bloodStock = inventory.stream()
                    .filter(item -> "BLOOD".equals(item.get("itemCategory")))
                    .mapToInt(item -> (Integer) item.get("qtyAvailable"))
                    .sum();
            facility.put("inventory", inventory);
            facility.put("bloodStock", bloodStock);
            facility.put("bloodAvailable", bloodStock > 0);
        });
        return facilities;
    }

    private List<Map<String, Object>> loadFleetUnits() {
        return jdbcTemplate.query(
                "SELECT id, call_sign, unit_class, has_cold_chain, home_zone, " +
                        "current_junction_id, status, station_facility_id, driver_name, driver_phone, " +
                        "nurse_name, is_demo_unit FROM fleet_units ORDER BY id",
                (resultSet, rowNumber) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", resultSet.getInt("id"));
                    row.put("callSign", resultSet.getString("call_sign"));
                    row.put("unitClass", resultSet.getString("unit_class"));
                    row.put("hasColdChain", resultSet.getBoolean("has_cold_chain"));
                    row.put("homeZone", resultSet.getString("home_zone"));
                    row.put("currentJunctionId", resultSet.getInt("current_junction_id"));
                    row.put("status", resultSet.getString("status"));
                    row.put("stationFacilityId", nullableInteger(resultSet, "station_facility_id"));
                    row.put("driverName", resultSet.getString("driver_name"));
                    row.put("driverPhone", resultSet.getString("driver_phone"));
                    row.put("nurseName", resultSet.getString("nurse_name"));
                    row.put("isDemoUnit", resultSet.getBoolean("is_demo_unit"));
                    return row;
                });
    }

    private List<Map<String, Object>> loadRequests(double clockMin) {
        LocalDateTime now = LocalDateTime.now();
        return jdbcTemplate.query(
                "SELECT id, request_type, priority_tier, origin_junction_id, dest_facility_id, " +
                        "req_amb_type, req_bed_type, req_item_code, cold_chain_required, status, created_at, " +
                        "workflow_status, requested_at, accepted_at, dispatched_at, arriving_at, arrived_at, " +
                        "hospital_id, hospital_name, hospital_phone, ambulance_id, vehicle_number, " +
                        "ambulance_type, driver_name, driver_phone, nurse_name, initial_eta_seconds, " +
                        "remaining_eta_seconds, estimated_arrival_at, distance_km, remaining_distance_km, " +
                        "ambulance_lat, ambulance_lng, route_progress, route_coords_json, patient_lat, patient_lng " +
                        "FROM dispatch_requests WHERE status IN " +
                        "('QUEUED', 'EN_ROUTE_PICKUP', 'EN_ROUTE_DEST') ORDER BY created_at, id",
                (resultSet, rowNumber) -> {
                    LocalDateTime createdAt = resultSet.getTimestamp("created_at").toLocalDateTime();
                    Enums.PriorityTier tier = Enums.PriorityTier.valueOf(resultSet.getString("priority_tier"));
                    double waitMins = Math.max(0.0, Duration.between(createdAt, now).toMillis() / 60_000.0);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("requestId", resultSet.getLong("id"));
                    row.put("requestType", resultSet.getString("request_type"));
                    row.put("priorityTier", tier.name());
                    row.put("priorityScore", TriageService.computePriorityScore(tier, waitMins));
                    row.put("waitMins", waitMins);
                    row.put("originJunctionId", resultSet.getInt("origin_junction_id"));
                    row.put("destinationFacilityId", nullableInteger(resultSet, "dest_facility_id"));
                    row.put("requiredAmbulanceType", resultSet.getString("req_amb_type"));
                    row.put("requiredBedType", resultSet.getString("req_bed_type"));
                    row.put("requiredItemCode", resultSet.getString("req_item_code"));
                    row.put("coldChainRequired", resultSet.getBoolean("cold_chain_required"));
                    String workflowStatus = resultSet.getString("workflow_status");
                    row.put("status", workflowStatus == null
                            ? resultSet.getString("status") : workflowStatus);
                    row.put("workflowStatus", workflowStatus);
                    row.put("requestedAt", timestampString(resultSet, "requested_at"));
                    row.put("acceptedAt", timestampString(resultSet, "accepted_at"));
                    row.put("dispatchedAt", timestampString(resultSet, "dispatched_at"));
                    row.put("arrivingAt", timestampString(resultSet, "arriving_at"));
                    row.put("arrivedAt", timestampString(resultSet, "arrived_at"));
                    row.put("hospitalId", nullableInteger(resultSet, "hospital_id"));
                    row.put("hospitalName", resultSet.getString("hospital_name"));
                    row.put("hospitalPhone", resultSet.getString("hospital_phone"));
                    row.put("ambulanceId", nullableInteger(resultSet, "ambulance_id"));
                    row.put("vehicleNumber", resultSet.getString("vehicle_number"));
                    row.put("ambulanceType", resultSet.getString("ambulance_type"));
                    row.put("driverName", resultSet.getString("driver_name"));
                    row.put("driverPhone", resultSet.getString("driver_phone"));
                    row.put("nurseName", resultSet.getString("nurse_name"));
                    row.put("initialEtaSeconds", nullableInteger(resultSet, "initial_eta_seconds"));
                    row.put("remainingEtaSeconds", nullableInteger(resultSet, "remaining_eta_seconds"));
                    row.put("estimatedArrivalAt", timestampString(resultSet, "estimated_arrival_at"));
                    row.put("distanceKm", nullableDouble(resultSet, "distance_km"));
                    row.put("remainingDistanceKm", nullableDouble(resultSet, "remaining_distance_km"));
                    row.put("ambulanceLat", nullableDouble(resultSet, "ambulance_lat"));
                    row.put("ambulanceLng", nullableDouble(resultSet, "ambulance_lng"));
                    row.put("routeProgress", resultSet.getDouble("route_progress"));
                    row.put("routeCoords", readJsonValue(resultSet.getString("route_coords_json")));
                    row.put("patientLat", nullableDouble(resultSet, "patient_lat"));
                    row.put("patientLng", nullableDouble(resultSet, "patient_lng"));
                    row.put("createdAt", createdAt.toString());
                    row.put("simClockMin", clockMin);
                    return row;
                });
    }

    private List<Map<String, Object>> loadActiveAssignments() {
        return jdbcTemplate.query(
                "SELECT da.id, da.request_id, da.unit_id, da.source_facility_id, da.target_facility_id, " +
                        "da.leg1_path_json, da.leg2_path_json, da.planned_eta_mins, da.actual_mins, " +
                        "da.cost_breakdown_json, da.reroute_count, da.was_preempted, da.batch_group_id, " +
                        "da.engine_mode FROM dispatch_assignments da JOIN dispatch_requests dr " +
                        "ON dr.id = da.request_id WHERE dr.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST') " +
                        "AND da.id = (SELECT MAX(last_assignment.id) FROM dispatch_assignments last_assignment " +
                        "WHERE last_assignment.request_id = dr.id) ORDER BY da.id",
                (resultSet, rowNumber) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("assignmentId", resultSet.getLong("id"));
                    row.put("requestId", resultSet.getLong("request_id"));
                    row.put("unitId", resultSet.getInt("unit_id"));
                    row.put("sourceFacilityId", nullableInteger(resultSet, "source_facility_id"));
                    row.put("targetFacilityId", nullableInteger(resultSet, "target_facility_id"));
                    row.put("leg1", readRoute(resultSet.getString("leg1_path_json")));
                    row.put("leg2", readRoute(resultSet.getString("leg2_path_json")));
                    row.put("plannedEtaMins", resultSet.getDouble("planned_eta_mins"));
                    row.put("actualMins", nullableDouble(resultSet, "actual_mins"));
                    row.put("costBreakdown", readJsonMap(resultSet.getString("cost_breakdown_json")));
                    row.put("rerouteCount", resultSet.getInt("reroute_count"));
                    row.put("wasPreempted", resultSet.getBoolean("was_preempted"));
                    row.put("batchGroupId", resultSet.getString("batch_group_id"));
                    row.put("engineMode", resultSet.getString("engine_mode"));
                    return row;
                });
    }

    private List<Map<String, Object>> loadActiveHolds() {
        return jdbcTemplate.query(
                "SELECT id, request_id, facility_id, resource_type, item_code, qty, hold_status, expires_at " +
                        "FROM resource_holds WHERE hold_status = 'HELD' ORDER BY id",
                (resultSet, rowNumber) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("holdId", resultSet.getLong("id"));
                    row.put("requestId", resultSet.getLong("request_id"));
                    row.put("facilityId", resultSet.getInt("facility_id"));
                    row.put("resourceType", resultSet.getString("resource_type"));
                    row.put("itemCode", resultSet.getString("item_code"));
                    row.put("qty", resultSet.getInt("qty"));
                    row.put("holdStatus", resultSet.getString("hold_status"));
                    row.put("expiresAt", resultSet.getTimestamp("expires_at").toInstant().toString());
                    return row;
                });
    }

    private List<Map<String, Object>> getRecentEvents(String simRunId, int limit) {
        return jdbcTemplate.query(
                "SELECT id, sim_run_id, sim_clock_min, event_type, request_id, unit_id, " +
                        "payload_json, created_at FROM simulation_events WHERE sim_run_id = ? " +
                        "ORDER BY id DESC LIMIT ?",
                (resultSet, rowNumber) -> eventMap(resultSet),
                simRunId, limit);
    }

    private Map<String, Object> eventMap(ResultSet resultSet) throws SQLException {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", resultSet.getLong("id"));
        event.put("simRunId", resultSet.getString("sim_run_id"));
        event.put("simClockMin", resultSet.getDouble("sim_clock_min"));
        event.put("eventType", resultSet.getString("event_type"));
        event.put("requestId", nullableLong(resultSet, "request_id"));
        event.put("unitId", nullableInteger(resultSet, "unit_id"));
        event.put("payload", readJsonMap(resultSet.getString("payload_json")));
        event.put("createdAt", timestampString(resultSet, "created_at"));
        return event;
    }

    private void publishEvent(String eventType, Long requestId, Integer unitId, Map<String, Object> payload) {
        SimulationState current = state;
        dispatchService.logEvent(current.simRunId(), current.simClockMin(),
                eventType, requestId, unitId, payload);
        Map<String, Object> event = new LinkedHashMap<>(payload);
        event.put("eventType", eventType);
        event.put("requestId", requestId);
        event.put("unitId", unitId);
        event.put("simRunId", current.simRunId());
        event.put("simClockMin", current.simClockMin());
        liveWebSocketHandler.broadcast("sim_event", event);
    }

    private List<Integer> routeEdges(ActiveRequest request) {
        LinkedHashSet<Integer> edgeIds = new LinkedHashSet<>();
        if (request.leg1() != null) {
            edgeIds.addAll(request.leg1().edgeIds());
        }
        if (request.leg2() != null) {
            edgeIds.addAll(request.leg2().edgeIds());
        }
        return List.copyOf(edgeIds);
    }

    private RouteResult readRoute(String json) {
        return json == null ? null : objectMapper.readValue(json, RouteResult.class);
    }

    private List<double[]> readJsonCoordinates(String json) {
        return json == null ? List.of()
                : objectMapper.readValue(json, new TypeReference<List<double[]>>() {
                });
    }

    private List<TrafficRoute.TrafficSegment> readTrafficSegments(String json) {
        return json == null ? List.of()
                : objectMapper.readValue(json, new TypeReference<List<TrafficRoute.TrafficSegment>>() {
                });
    }

    static double simulatedProgress(double initialEtaSeconds, double elapsedSeconds, double speedMultiplier) {
        if (initialEtaSeconds <= 0 || elapsedSeconds < 0 || speedMultiplier <= 0) {
            throw new IllegalArgumentException("ETA, elapsed time, and playback multiplier must be positive");
        }
        return Math.min(1.0, elapsedSeconds * speedMultiplier / initialEtaSeconds);
    }

    static double[] interpolateTrafficRoute(
            List<double[]> route,
            double progress,
            List<TrafficRoute.TrafficSegment> segments,
            double fallbackSpeedKmh) {
        if (route.size() < 2) return route.isEmpty() ? new double[]{0, 0} : route.getFirst().clone();
        double safeFallbackSpeed = segments.isEmpty() || fallbackSpeedKmh <= 0
                ? 45.0 : Math.min(55.0, Math.max(20.0, fallbackSpeedKmh));
        double[] edgeWeights = new double[route.size() - 1];
        double[] edgeDistances = new double[edgeWeights.length];
        for (int edge = 0; edge < edgeWeights.length; edge++) {
            edgeDistances[edge] = segmentDistanceKm(route.get(edge), route.get(edge + 1));
        }
        double totalWeight = 0.0;
        for (int edge = 0; edge < edgeWeights.length; edge++) {
            double speed = safeFallbackSpeed;
            for (TrafficRoute.TrafficSegment segment : segments) {
                if (edge >= segment.startIdx() && edge < segment.endIdx()) {
                    speed = segment.speedKmh() > 0
                            ? Math.min(55.0, Math.max(20.0, segment.speedKmh()))
                            : switch (segment.category() == null ? "" : segment.category().toUpperCase()) {
                                case "SEVERE" -> 22.0;
                                case "HEAVY" -> 27.0;
                                case "MODERATE" -> 35.0;
                                default -> 45.0;
                            };
                    break;
                }
            }
            double edgeKm = edgeDistances[edge];
            double turnFactor = 1.0;
            if (edge > 0 && edge + 1 < route.size() - 1) {
                double turnDegrees = Math.abs(bearingDelta(
                        route.get(edge - 1), route.get(edge), route.get(edge + 1)));
                if (turnDegrees > 35.0) {
                    turnFactor = 1.0 + Math.min(0.55, turnDegrees / 180.0);
                }
            }
            double junctionPauseHours = turnFactor > 1.0 ? 4.0 / 3600.0 : 0.0;
            edgeWeights[edge] = edgeKm / speed * turnFactor + junctionPauseHours;
            totalWeight += edgeWeights[edge];
        }
        if (totalWeight <= 0) return interpolateRoute(route, progress);
        double targetWeight = totalWeight * Math.max(0.0, Math.min(1.0, progress));
        for (int edge = 0; edge < edgeWeights.length; edge++) {
            if (targetWeight <= edgeWeights[edge] || edge == edgeWeights.length - 1) {
                double ratio = edgeWeights[edge] <= 0
                        ? 1.0 : Math.min(1.0, targetWeight / edgeWeights[edge]);
                double[] first = route.get(edge);
                double[] second = route.get(edge + 1);
                return new double[]{
                        first[0] + (second[0] - first[0]) * ratio,
                        first[1] + (second[1] - first[1]) * ratio
                };
            }
            targetWeight -= edgeWeights[edge];
        }
        return route.getLast().clone();
    }

    private static double bearingDelta(double[] before, double[] pivot, double[] after) {
        double first = Math.toDegrees(Math.atan2(pivot[0] - before[0], pivot[1] - before[1]));
        double second = Math.toDegrees(Math.atan2(after[0] - pivot[0], after[1] - pivot[1]));
        double delta = (second - first + 540.0) % 360.0 - 180.0;
        return Math.abs(delta);
    }

    private static double[] interpolateRoute(List<double[]> route, double progress) {
        double totalKm = 0.0;
        double[] segmentLengths = new double[route.size() - 1];
        for (int i = 0; i < route.size() - 1; i++) {
            double[] first = route.get(i);
            double[] second = route.get(i + 1);
            segmentLengths[i] = segmentDistanceKm(first, second);
            totalKm += segmentLengths[i];
        }
        if (totalKm == 0.0) {
            return route.get(route.size() - 1).clone();
        }
        double targetKm = totalKm * progress;
        for (int i = 0; i < segmentLengths.length; i++) {
            double segmentKm = segmentLengths[i];
            if (targetKm <= segmentKm || i == segmentLengths.length - 1) {
                double ratio = segmentKm == 0.0 ? 1.0 : Math.min(1.0, targetKm / segmentKm);
                double[] first = route.get(i);
                double[] second = route.get(i + 1);
                return new double[]{
                        first[0] + (second[0] - first[0]) * ratio,
                        first[1] + (second[1] - first[1]) * ratio
                };
            }
            targetKm -= segmentKm;
        }
        return route.get(route.size() - 1).clone();
    }

    private static double segmentDistanceKm(double[] first, double[] second) {
        double lat1 = Math.toRadians(first[1]);
        double lat2 = Math.toRadians(second[1]);
        double deltaLat = lat2 - lat1;
        double deltaLng = Math.toRadians(second[0] - first[0]);
        double a = Math.sin(deltaLat / 2) * Math.sin(deltaLat / 2)
                + Math.cos(lat1) * Math.cos(lat2)
                * Math.sin(deltaLng / 2) * Math.sin(deltaLng / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        return segmentDistanceKm(new double[]{lng1, lat1}, new double[]{lng2, lat2});
    }

    static boolean withinArrivalGeofence(
            double ambulanceLat,
            double ambulanceLng,
            double patientLat,
            double patientLng,
            int geofenceMeters) {
        return geofenceMeters > 0 && Double.isFinite(ambulanceLat) && Double.isFinite(ambulanceLng)
                && Double.isFinite(patientLat) && Double.isFinite(patientLng)
                && Math.abs(ambulanceLat) <= 90 && Math.abs(patientLat) <= 90
                && Math.abs(ambulanceLng) <= 180 && Math.abs(patientLng) <= 180
                && haversineKm(ambulanceLat, ambulanceLng, patientLat, patientLng)
                <= geofenceMeters / 1000.0;
    }

    private Object readJsonValue(String json) {
        return json == null ? null : objectMapper.readValue(json, Object.class);
    }

    private Map<String, Object> readJsonMap(String json) {
        return json == null ? null : objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
        });
    }

    private static String timestampString(ResultSet resultSet, String column) throws SQLException {
        Timestamp timestamp = resultSet.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    private static Integer nullableInteger(ResultSet resultSet, String column) throws SQLException {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }

    private static List<Map<String, Object>> mapList(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> source)) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            source.forEach((key, field) -> {
                if (key instanceof String stringKey) row.put(stringKey, field);
            });
            result.add(row);
        }
        return result;
    }

    private static Integer integerValue(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    private static Long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    private static Long nullableLong(ResultSet resultSet, String column) throws SQLException {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    private static Double nullableDouble(ResultSet resultSet, String column) throws SQLException {
        double value = resultSet.getDouble(column);
        return resultSet.wasNull() ? null : value;
    }

    private static boolean isStale(Timestamp lastReportedAt) {
        return lastReportedAt == null
                || lastReportedAt.toLocalDateTime().isBefore(LocalDateTime.now().minusMinutes(15));
    }

    private static String csvField(Object value) {
        String field = value == null ? "" : value.toString();
        if (field.contains(",") || field.contains("\"") || field.contains("\r") || field.contains("\n")) {
            return "\"" + field.replace("\"", "\"\"") + "\"";
        }
        return field;
    }

    private synchronized double nextRandomDouble() {
        return random.nextDouble();
    }

    private synchronized int nextRandomInt(int bound) {
        return random.nextInt(bound);
    }

    private record SimulationState(
            String simRunId,
            boolean running,
            int speed,
            boolean rushHour,
            double simClockMin,
            Enums.EngineMode activeEngineMode) {
        private SimulationState withRunning(boolean value) {
            return new SimulationState(simRunId, value, speed, rushHour, simClockMin, activeEngineMode);
        }

        private SimulationState withSpeed(int value) {
            return new SimulationState(simRunId, running, value, rushHour, simClockMin, activeEngineMode);
        }

        private SimulationState withRushHour(boolean value) {
            return new SimulationState(simRunId, running, speed, value, simClockMin, activeEngineMode);
        }

        private SimulationState withClock(double value) {
            return new SimulationState(simRunId, running, speed, rushHour, value, activeEngineMode);
        }

        private SimulationState withEngineMode(Enums.EngineMode value) {
            return new SimulationState(simRunId, running, speed, rushHour, simClockMin, value);
        }
    }

    private record ActiveRequest(
            long requestId,
            String status,
            int unitId,
            Integer targetFacilityId,
            double plannedEtaMins,
            RouteResult leg1,
            RouteResult leg2) {
    }

    private record HospitalProgress(
            long requestId,
            String workflowStatus,
            Timestamp acceptedAt,
            Timestamp dispatchedAt,
            Timestamp arrivedAt,
            Timestamp hospitalArrivedAt,
            int initialEtaSeconds,
            double simSpeedMultiplier,
            String trafficSegmentsJson,
            Double distanceKm,
            List<double[]> route,
            String hospitalName,
            Double patientLat,
            Double patientLng,
            Double hospitalLat,
            Double hospitalLng,
            Double hospitalDistanceKm,
            Integer destFacilityId) {
    }

    private record HospitalProgressLock(
            String workflowStatus,
            Integer ambulanceId,
            int originJunctionId,
            String hospitalSource,
            Integer destFacilityId) {
    }

    private record WaitingHospitalRequest(long requestId, String workflowStatus) {
    }
}
