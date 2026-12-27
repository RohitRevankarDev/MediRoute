package com.medroute.dispatch;

import com.medroute.logistics.LogisticsService;
import com.medroute.config.AppProperties;
import com.medroute.model.DispatchModels.CreateRequestCommand;
import com.medroute.model.DispatchModels.DisqualifiedCandidate;
import com.medroute.model.DispatchModels.DispatchOutcome;
import com.medroute.model.DispatchModels.ExplainableScorecard;
import com.medroute.model.DispatchModels.HospitalAssignment;
import com.medroute.model.DispatchModels.HospitalDestination;
import com.medroute.model.DispatchModels.NearbyFacilityItem;
import com.medroute.model.DispatchModels.PatientRequestDetails;
import com.medroute.model.DispatchModels.RerouteAlert;
import com.medroute.model.DispatchModels.RouteResult;
import com.medroute.model.DispatchModels.TurnInstruction;
import com.medroute.model.Enums;
import com.medroute.routing.TrafficRoute;
import com.medroute.routing.TrafficRoutingService;
import com.medroute.router.GraphRouterService;
import com.medroute.triage.TriageService;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class DispatchService {
    private static final int CREW_TURNOUT_BUFFER_SECONDS = 60;
    private static final Logger LOGGER = LoggerFactory.getLogger(DispatchService.class);
    private static final double STALE_HOSPITAL_PENALTY_MINS = 6.0;
    private static final int REQUIRED_HOLD_QTY = 1;
    private static final int HOLD_TTL_MINS = 10;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final GraphRouterService graphRouterService;
    private final TriageService triageService;
    private final LogisticsService logisticsService;
    private final ObjectMapper objectMapper;
    private final AppProperties appProperties;
    private final TrafficRoutingService trafficRoutingService;

    public DispatchService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            GraphRouterService graphRouterService,
            TriageService triageService,
            LogisticsService logisticsService,
            ObjectMapper objectMapper,
            AppProperties appProperties,
            TrafficRoutingService trafficRoutingService) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.graphRouterService = graphRouterService;
        this.triageService = triageService;
        this.logisticsService = logisticsService;
        this.objectMapper = objectMapper;
        this.appProperties = appProperties;
        this.trafficRoutingService = trafficRoutingService;
    }

    private boolean lockUnitRows(List<Integer> unitIds) {
        if (unitIds.isEmpty()) {
            return true;
        }
        List<Integer> ordered = unitIds.stream().distinct().sorted().toList();
        List<Integer> locked = jdbcTemplate.query(
                "SELECT id FROM fleet_units WHERE id IN (" + placeholders(ordered.size()) +
                        ") ORDER BY id FOR UPDATE",
                (resultSet, rowNumber) -> resultSet.getInt("id"),
                ordered.toArray());
        return new HashSet<>(locked).containsAll(ordered);
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(1)
    public void restoreActiveEdgeLoads() {
        jdbcTemplate.query(
                "SELECT da.leg1_path_json, da.leg2_path_json FROM dispatch_assignments da " +
                        "JOIN dispatch_requests dr ON dr.id = da.request_id " +
                        "WHERE dr.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST') " +
                        "AND da.id = (SELECT MAX(last_assignment.id) FROM dispatch_assignments last_assignment " +
                        "WHERE last_assignment.request_id = dr.id) ORDER BY da.id",
                (resultSet, rowNumber) -> {
                    LinkedHashSet<Integer> edges = new LinkedHashSet<>();
                    collectRouteEdges(resultSet.getString("leg1_path_json"), edges);
                    collectRouteEdges(resultSet.getString("leg2_path_json"), edges);
                    graphRouterService.registerActiveEdges(List.copyOf(edges));
                    return "loaded";
                });
    }

    public DispatchOutcome createAndDispatchRequest(CreateRequestCommand command, Set<Integer> excludedUnitIds) {
        return createAndDispatchRequest(command, excludedUnitIds, null);
    }

    public DispatchOutcome createAndDispatchRequest(
            CreateRequestCommand command,
            Set<Integer> excludedUnitIds,
            PatientRequestDetails patientDetails) {
        validateCommand(command);
        Set<Integer> excluded = excludedUnitIds == null ? Set.of() : Set.copyOf(excludedUnitIds);
        DispatchOutcome existing = findExistingOutcome(command.idempotencyKey(), true);
        if (existing != null) {
            return existing;
        }

        long requestId;
        try {
            Long inserted = transactionTemplate.execute(status -> {
                Long createdId = insertRequest(command, null);
                if (createdId != null && patientDetails != null) {
                    storePatientDetails(createdId, patientDetails);
                }
                return createdId;
            });
            if (inserted == null) {
                throw new IllegalStateException("Request creation transaction returned no request id");
            }
            requestId = inserted;
        } catch (DuplicateKeyException duplicateKeyException) {
            DispatchOutcome duplicate = findExistingOutcome(command.idempotencyKey(), true);
            if (duplicate != null) {
                return duplicate;
            }
            throw duplicateKeyException;
        }

        DispatchOutcome outcome = dispatchQueuedRequest(requestId, excluded,
                command.engineMode(), command.simRunId(), command.simClockMin());
        if (!outcome.assigned()) {
            return outcome;
        }
        Long linkedBloodRequestId = maybeCreateLinkedBloodRequest(command, outcome, requestId);
        if (linkedBloodRequestId == null) {
            return outcome;
        }
        ExplainableScorecard linkedScorecard = withLinkedBloodRequest(outcome.scorecard(), linkedBloodRequestId);
        jdbcTemplate.update(
                "UPDATE dispatch_assignments SET cost_breakdown_json = ? WHERE id = ?",
                objectMapper.writeValueAsString(linkedScorecard), outcome.assignmentId());
        return new DispatchOutcome(outcome.requestId(), outcome.assignmentId(), false, true,
                outcome.preemptedRequestId(), linkedBloodRequestId, outcome.status(), outcome.unitId(),
                outcome.targetFacilityId(), outcome.leg1(), outcome.leg2(), linkedScorecard,
                outcome.message() + " Linked blood request " + linkedBloodRequestId + " was created.");
    }

    public DispatchOutcome createHospitalRequest(
            CreateRequestCommand command,
            String clientSessionId,
            double patientLat,
            double patientLng,
            Double accuracyMeters) {
        return createHospitalRequest(command, clientSessionId, patientLat, patientLng, accuracyMeters, null);
    }

    public DispatchOutcome createHospitalRequest(
            CreateRequestCommand command,
            String clientSessionId,
            double patientLat,
            double patientLng,
            Double accuracyMeters,
            HospitalDestination selectedHospital) {
        return createHospitalRequest(command, clientSessionId, patientLat, patientLng,
                accuracyMeters, selectedHospital, null);
    }

    public DispatchOutcome createHospitalRequest(
            CreateRequestCommand command,
            String clientSessionId,
            double patientLat,
            double patientLng,
            Double accuracyMeters,
            HospitalDestination selectedHospital,
            PatientRequestDetails patientDetails) {
        validateCommand(command);
        if (command.requestType() != Enums.RequestType.EMERGENCY || command.destFacilityId() == null) {
            throw new IllegalArgumentException("A hospital desk request requires an emergency and a destination hospital");
        }
        if (clientSessionId == null || clientSessionId.isBlank() || clientSessionId.length() > 80) {
            throw new IllegalArgumentException("A valid patient session id is required");
        }
        if (!Double.isFinite(patientLat) || !Double.isFinite(patientLng)
                || patientLat < -90 || patientLat > 90 || patientLng < -180 || patientLng > 180) {
            throw new IllegalArgumentException("Patient coordinates are invalid");
        }
        if (accuracyMeters != null && (!Double.isFinite(accuracyMeters) || accuracyMeters < 0)) {
            throw new IllegalArgumentException("Location accuracy must be a non-negative number");
        }

        DispatchOutcome existing = findExistingOutcome(command.idempotencyKey(), true);
        if (existing != null) {
            return withWorkflowStatus(existing);
        }

        Map<String, Object> hospital = jdbcTemplate.query(
                "SELECT f.id, f.name, f.phone, j.lat, j.lng FROM facilities f " +
                        "JOIN junctions j ON j.id = f.junction_id " +
                        "WHERE f.id = ? AND f.facility_type = 'HOSPITAL'",
                resultSet -> resultSet.next()
                        ? Map.of("id", resultSet.getInt("id"),
                        "name", resultSet.getString("name"),
                        "phone", resultSet.getString("phone") == null ? "" : resultSet.getString("phone"),
                        "lat", resultSet.getDouble("lat"),
                        "lng", resultSet.getDouble("lng"))
                        : null,
                command.destFacilityId());
        if (hospital == null) {
            throw new IllegalArgumentException("The selected destination is not a hospital");
        }
        String hospitalName = selectedHospital == null
                ? (String) hospital.get("name") : nonBlank(selectedHospital.name(), null);
        String hospitalPhone = selectedHospital == null
                ? (String) hospital.get("phone") : nonBlank(selectedHospital.phone(), null);
        double hospitalLat = selectedHospital == null
                ? (double) hospital.get("lat") : selectedHospital.lat();
        double hospitalLng = selectedHospital == null
                ? (double) hospital.get("lng") : selectedHospital.lng();
        String hospitalSource = selectedHospital == null
                ? "CITY_GRAPH" : nonBlank(selectedHospital.source(), "OVERPASS");
        if (!Set.of("OVERPASS", "CACHE", "CITY_GRAPH", "DEMO_FALLBACK").contains(hospitalSource)) {
            throw new IllegalArgumentException("The selected hospital source is invalid");
        }
        if (hospitalName == null || hospitalName.isBlank() || !Double.isFinite(hospitalLat)
                || !Double.isFinite(hospitalLng) || hospitalLat < -90 || hospitalLat > 90
                || hospitalLng < -180 || hospitalLng > 180) {
            throw new IllegalArgumentException("The selected hospital details are invalid");
        }
        if (selectedHospital != null && (!Double.isFinite(selectedHospital.distanceKm())
                || selectedHospital.distanceKm() < 0 || selectedHospital.distanceKm() > 500
                || selectedHospital.etaSeconds() < 0 || selectedHospital.etaSeconds() > 86_400)) {
            throw new IllegalArgumentException("The selected hospital route estimate is invalid");
        }
        double hospitalDistanceKm = selectedHospital == null || selectedHospital.distanceKm() <= 0
                ? distanceKm(hospitalLat, hospitalLng, patientLat, patientLng)
                : selectedHospital.distanceKm();
        hospitalDistanceKm = Math.max(0.01, hospitalDistanceKm);
        int hospitalEtaSeconds = selectedHospital == null || selectedHospital.etaSeconds() <= 0
                ? (int) Math.ceil(hospitalDistanceKm / 30.0 * 3600.0)
                : selectedHospital.etaSeconds();
        hospitalEtaSeconds = Math.max(1, hospitalEtaSeconds);
        List<double[]> routeCoordinates = hospitalRoute(
                selectedHospital == null ? null : selectedHospital.routeCoords(),
                hospitalLat, hospitalLng, patientLat, patientLng);

        final double resolvedHospitalDistanceKm = hospitalDistanceKm;
        final int resolvedHospitalEtaSeconds = hospitalEtaSeconds;
        Timestamp requestedAt = Timestamp.from(Instant.now());
        String routeJson = objectMapper.writeValueAsString(routeCoordinates);
        long requestId;
        try {
            Long inserted = transactionTemplate.execute(status -> {
                Long createdId = insertRequest(command, null);
                if (createdId == null) {
                    return null;
                }
                jdbcTemplate.update(
                        "UPDATE dispatch_requests SET workflow_status = 'REQUESTED', requested_at = ?, " +
                                "hospital_id = ?, hospital_name = ?, hospital_phone = ?, hospital_place_id = ?, " +
                                "hospital_source = ?, hospital_lat = ?, hospital_lng = ?, hospital_distance_km = ?, " +
                                "hospital_eta_seconds = ?, route_coords_json = ?, initial_eta_seconds = ?, " +
                                "remaining_eta_seconds = ?, distance_km = ?, remaining_distance_km = ?, " +
                                "client_session_id = ?, patient_lat = ?, patient_lng = ?, patient_accuracy_meters = ?, " +
                                "patient_user_id = ?, guest_session_id = ?, patient_display_name = ?, " +
                                "patient_contact_phone = ?, patient_blood_group = ?, patient_gate_note = ? " +
                                "WHERE id = ?",
                        requestedAt, hospital.get("id"), hospitalName, hospitalPhone,
                        selectedHospital == null ? null : selectedHospital.placeId(), hospitalSource,
                        hospitalLat, hospitalLng, resolvedHospitalDistanceKm, resolvedHospitalEtaSeconds, routeJson,
                        resolvedHospitalEtaSeconds, resolvedHospitalEtaSeconds,
                        resolvedHospitalDistanceKm, resolvedHospitalDistanceKm,
                        clientSessionId, patientLat, patientLng, accuracyMeters,
                        patientDetails == null ? null : patientDetails.patientUserId(),
                        patientDetails == null ? null : patientDetails.guestSessionId(),
                        patientDetails == null ? null : optionalText(patientDetails.patientDisplayName()),
                        patientDetails == null ? null : optionalText(patientDetails.patientContactPhone()),
                        patientDetails == null ? null : optionalText(patientDetails.patientBloodGroup()),
                        patientDetails == null ? null : optionalText(patientDetails.patientGateNote()),
                        createdId);
                return createdId;
            });
            if (inserted == null) {
                throw new IllegalStateException("Hospital request transaction returned no request id");
            }
            requestId = inserted;
        } catch (DuplicateKeyException duplicateKeyException) {
            DispatchOutcome duplicate = findExistingOutcome(command.idempotencyKey(), true);
            if (duplicate != null) {
                return withWorkflowStatus(duplicate);
            }
            throw duplicateKeyException;
        }
        LOGGER.info("Hospital destination selected from {} for dispatch request {}", hospitalSource, requestId);
        return new DispatchOutcome(requestId, null, false, false, null, null,
                "REQUESTED", null, command.destFacilityId(), null, null, null,
                "Emergency request sent to the hospital desk.");
    }

    public void updatePatientDetails(long requestId, PatientRequestDetails patientDetails) {
        transactionTemplate.executeWithoutResult(status -> {
            PatientDetailsOwner owner = jdbcTemplate.query(
                    "SELECT patient_user_id, guest_session_id, workflow_status FROM dispatch_requests " +
                            "WHERE id = ? ORDER BY id FOR UPDATE",
                    resultSet -> resultSet.next()
                            ? new PatientDetailsOwner(
                            nullableLong(resultSet, "patient_user_id"),
                            resultSet.getString("guest_session_id"),
                            resultSet.getString("workflow_status"))
                            : null,
                    requestId);
            if (owner == null) {
                throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
            }
            if (!Set.of("REQUESTED", "ESCALATED", "ACCEPTED", "DISPATCHED", "ARRIVING",
                    "ARRIVED", "AT_SCENE", "IN_TRANSIT_TO_HOSPITAL", "HANDOVER_AT_ER")
                    .contains(owner.workflowStatus())) {
                throw new IllegalStateException("Patient details can only be changed while dispatch is active");
            }
            if (!sameOwner(owner.patientUserId(), owner.guestSessionId(), patientDetails)) {
                throw new IllegalArgumentException("This dispatch does not belong to the current patient session");
            }
            jdbcTemplate.update(
                    "UPDATE dispatch_requests SET patient_display_name = ?, patient_contact_phone = ?, " +
                            "patient_gate_note = ?, patient_blood_group = ? WHERE id = ?",
                    optionalText(patientDetails.patientDisplayName()),
                    optionalText(patientDetails.patientContactPhone()),
                    optionalText(patientDetails.patientGateNote()),
                    optionalText(patientDetails.patientBloodGroup()), requestId);
        });
    }

    private void storePatientDetails(long requestId, PatientRequestDetails details) {
        if ((details.patientUserId() == null) == (details.guestSessionId() == null)) {
            throw new IllegalArgumentException("A patient request must have exactly one authenticated or guest owner");
        }
        jdbcTemplate.update(
                "UPDATE dispatch_requests SET patient_user_id = ?, guest_session_id = ?, " +
                        "client_session_id = COALESCE(client_session_id, ?), " +
                        "patient_display_name = ?, patient_contact_phone = ?, patient_blood_group = ?, " +
                        "patient_gate_note = ? WHERE id = ?",
                details.patientUserId(), details.guestSessionId(), details.guestSessionId(),
                optionalText(details.patientDisplayName()), optionalText(details.patientContactPhone()),
                optionalText(details.patientBloodGroup()), optionalText(details.patientGateNote()), requestId);
    }

    private static boolean sameOwner(
            Long ownerUserId, String ownerGuestSessionId, PatientRequestDetails details) {
        if (details.patientUserId() != null) {
            return details.patientUserId().equals(ownerUserId);
        }
        return details.guestSessionId() != null && details.guestSessionId().equals(ownerGuestSessionId);
    }

    private static String optionalText(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public DispatchOutcome acceptHospitalRequest(
            long requestId,
            HospitalAssignment requestedAssignment,
            Enums.EngineMode engineMode,
            String simRunId,
            double simClockMin) {
        String currentWorkflowStatus = workflowStatus(requestId);
        if (!"REQUESTED".equals(currentWorkflowStatus) && !"ESCALATED".equals(currentWorkflowStatus)) {
            DispatchOutcome existing = findOutcomeForRequest(requestId);
            if (existing != null && existing.assigned()) {
                return withWorkflowStatus(existing);
            }
            throw new IllegalStateException("This request is no longer waiting for hospital acceptance");
        }
        String hospitalSource = jdbcTemplate.query(
                "SELECT hospital_source FROM dispatch_requests WHERE id = ?",
                resultSet -> resultSet.next() ? resultSet.getString("hospital_source") : null,
                requestId);
        if ("OVERPASS".equals(hospitalSource) || "CACHE".equals(hospitalSource)) {
            RequestRow request = loadRequest(requestId);
            if (request == null) {
                throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
            }
            TrafficEndpoints endpoints = loadTrafficEndpoints(requestId);
            TrafficRoute trafficRoute = trafficRoutingService.route(
                    endpoints.hospitalLat(), endpoints.hospitalLng(),
                    endpoints.patientLat(), endpoints.patientLng());
            trafficRoute = ensureUsableTrafficRoute(trafficRoute, endpoints.hospitalLat(), endpoints.hospitalLng(),
                    endpoints.patientLat(), endpoints.patientLng());
            return acceptDynamicHospitalRequest(request, requestedAssignment, trafficRoute);
        }

        RequestRow request = loadRequest(requestId);
        if (request == null) {
            throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
        }
        boolean blsFallbackSelected = false;
        String originalRequestedClass = request.reqAmbType();
        Set<Integer> excludedUnitIds = Set.of();
        if (requestedAssignment != null && requestedAssignment.ambulanceId() != null) {
            SelectedUnit selectedUnit = jdbcTemplate.query(
                    "SELECT id, status, unit_class FROM fleet_units WHERE id = ?",
                    resultSet -> resultSet.next()
                            ? new SelectedUnit(resultSet.getInt("id"),
                            resultSet.getString("status"), resultSet.getString("unit_class"))
                            : null,
                    requestedAssignment.ambulanceId());
            if (selectedUnit == null || !"IDLE".equals(selectedUnit.status())) {
                throw new IllegalStateException("The selected ambulance is no longer available");
            }
            Enums.UnitClass requiredClass = requestedAmbulanceClass(request);
            String requiredClassName = requiredClass.name();
            if (!requiredClassName.equals(selectedUnit.unitClass())) {
                boolean canUseBlsFallback = requiredClass == Enums.UnitClass.ALS_AMB
                        && "BLS_AMB".equals(selectedUnit.unitClass())
                        && request.requestType() == Enums.RequestType.EMERGENCY
                        && request.priorityTier() == Enums.PriorityTier.P1
                        && Integer.valueOf(0).equals(jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM fleet_units " +
                                        "WHERE status = 'IDLE' AND unit_class = 'ALS_AMB'",
                                Integer.class));
                if (!canUseBlsFallback) {
                    throw new IllegalStateException("Select an available "
                            + (requiredClass == Enums.UnitClass.ALS_AMB ? "ALS" : "BLS")
                            + " ambulance for this request");
                }
                blsFallbackSelected = true;
                jdbcTemplate.update(
                        "UPDATE dispatch_requests SET req_amb_type = 'BLS_AMB' " +
                                "WHERE id = ? AND workflow_status IN ('REQUESTED', 'ESCALATED')",
                        requestId);
            }
            excludedUnitIds = new HashSet<>(jdbcTemplate.query(
                    "SELECT id FROM fleet_units WHERE status = 'IDLE' AND unit_class IN ('ALS_AMB', 'BLS_AMB') " +
                            "AND id <> ? ORDER BY id",
                    (resultSet, rowNumber) -> resultSet.getInt("id"),
                    requestedAssignment.ambulanceId()));
        }

        DispatchOutcome outcome;
        try {
            outcome = dispatchQueuedRequest(
                    requestId, excludedUnitIds, engineMode, simRunId, simClockMin);
        } catch (RuntimeException exception) {
            if (blsFallbackSelected) {
                jdbcTemplate.update(
                        "UPDATE dispatch_requests SET req_amb_type = ? " +
                                "WHERE id = ? AND workflow_status IN ('REQUESTED', 'ESCALATED')",
                        originalRequestedClass, requestId);
            }
            throw exception;
        }
        if (!outcome.assigned()) {
            if (blsFallbackSelected) {
                jdbcTemplate.update(
                        "UPDATE dispatch_requests SET req_amb_type = ? " +
                                "WHERE id = ? AND workflow_status IN ('REQUESTED', 'ESCALATED')",
                        originalRequestedClass, requestId);
            }
            DispatchOutcome latest = findOutcomeForRequest(requestId);
            if (latest != null && latest.assigned()) {
                return withWorkflowStatus(latest);
            }
            return outcome;
        }
        if (outcome.leg1() == null || outcome.leg1().polyline().isEmpty()) {
            throw new IllegalStateException("The ambulance assignment did not include a routable pickup path");
        }

        UnitIdentity unit = jdbcTemplate.query(
                "SELECT id, call_sign, unit_class, driver_name, driver_phone, nurse_name " +
                        "FROM fleet_units WHERE id = ?",
                resultSet -> resultSet.next()
                        ? new UnitIdentity(resultSet.getInt("id"), resultSet.getString("call_sign"),
                        resultSet.getString("unit_class"), resultSet.getString("driver_name"),
                        resultSet.getString("driver_phone"), resultSet.getString("nurse_name"))
                        : null,
                outcome.unitId());
        if (unit == null) {
            throw new IllegalStateException("The assigned ambulance could not be loaded");
        }

        HospitalRouting routing = jdbcTemplate.query(
                "SELECT dr.hospital_name, dr.hospital_phone, dr.hospital_lat, dr.hospital_lng, " +
                        "dr.hospital_distance_km, dr.route_coords_json, dr.patient_lat, dr.patient_lng, " +
                        "f.name AS fallback_name, f.phone AS fallback_phone, j.lat AS fallback_lat, " +
                        "j.lng AS fallback_lng FROM dispatch_requests dr " +
                        "LEFT JOIN facilities f ON f.id = dr.dest_facility_id " +
                        "LEFT JOIN junctions j ON j.id = f.junction_id WHERE dr.id = ?",
                resultSet -> resultSet.next()
                        ? new HospitalRouting(
                        resultSet.getString("hospital_name"),
                        resultSet.getString("hospital_phone"),
                        nullableDouble(resultSet, "hospital_lat"),
                        nullableDouble(resultSet, "hospital_lng"),
                        nullableDouble(resultSet, "hospital_distance_km"),
                        resultSet.getString("route_coords_json"),
                        nullableDouble(resultSet, "patient_lat"),
                        nullableDouble(resultSet, "patient_lng"),
                        resultSet.getString("fallback_name"),
                        resultSet.getString("fallback_phone"),
                        nullableDouble(resultSet, "fallback_lat"),
                        nullableDouble(resultSet, "fallback_lng"))
                        : null,
                requestId);
        if (routing == null || routing.patientLat() == null || routing.patientLng() == null) {
            throw new IllegalStateException("Patient or hospital coordinates are missing from the dispatch");
        }
        String hospitalName = nonBlank(routing.hospitalName(), routing.fallbackName());
        String hospitalPhone = nonBlank(routing.hospitalPhone(), routing.fallbackPhone());
        Double hospitalLat = routing.hospitalLat() == null ? routing.fallbackLat() : routing.hospitalLat();
        Double hospitalLng = routing.hospitalLng() == null ? routing.fallbackLng() : routing.hospitalLng();
        if (hospitalName == null || hospitalLat == null || hospitalLng == null) {
            throw new IllegalStateException("The selected destination hospital could not be loaded");
        }
        TrafficRoute trafficRoute = trafficRoutingService.route(
                hospitalLat, hospitalLng, routing.patientLat(), routing.patientLng());
        trafficRoute = ensureUsableTrafficRoute(trafficRoute, hospitalLat, hospitalLng,
                routing.patientLat(), routing.patientLng());
        List<double[]> routeCoordinates = databaseRouteCoordinates(trafficRoute);
        double distanceKm = Math.max(0.01, trafficRoute.distanceMeters() / 1000.0);
        int etaSeconds = Math.max(1, trafficRoute.liveDurationSeconds());
        Timestamp acceptedAt = Timestamp.from(Instant.now());
        double[] firstCoordinate = routeCoordinates.get(0);
        String unitType = "ALS_AMB".equals(unit.unitClass()) ? "ALS"
                : "BLS_AMB".equals(unit.unitClass()) ? "BLS" : "ICU";
        HospitalAssignment assignment = requestedAssignment == null
                ? new HospitalAssignment(null, null, null, null, null, null)
                : requestedAssignment;
        String vehicleNumber = unit.callSign();
        String ambulanceType = unitType;
        String driverName = nonBlank(assignment.driverName(),
                nonBlank(unit.driverName(), "Assigned response crew"));
        String driverPhone = nonBlank(assignment.driverPhone(), unit.driverPhone());
        String nurseName = nonBlank(assignment.nurseName(),
                nonBlank(unit.nurseName(), "On-duty paramedic"));
        int updated = jdbcTemplate.update(
                "UPDATE dispatch_requests SET workflow_status = 'ACCEPTED', status = 'ACCEPTED', accepted_at = ?, dispatched_at = NULL, " +
                        "hospital_name = ?, hospital_phone = ?, ambulance_id = ?, " +
                        "vehicle_number = ?, ambulance_type = ?, driver_name = ?, driver_phone = ?, nurse_name = ?, " +
                        "initial_eta_seconds = ?, remaining_eta_seconds = ?, " +
                        "estimated_arrival_at = DATE_ADD(?, INTERVAL ? SECOND), distance_km = ?, " +
                        "remaining_distance_km = ?, traffic_source = ?, traffic_delay_seconds = ?, " +
                        "no_traffic_eta_seconds = ?, traffic_level = ?, traffic_segments_json = ?, " +
                        "last_traffic_refresh_at = ?, extended_eta_flag = ?, sim_speed_multiplier = ?, " +
                        "ambulance_lat = ?, ambulance_lng = ?, route_progress = 0, route_coords_json = ? " +
                        "WHERE id = ? AND workflow_status IN ('REQUESTED', 'ESCALATED')",
                acceptedAt, hospitalName, hospitalPhone,
                unit.id(), vehicleNumber, ambulanceType, driverName, driverPhone, nurseName,
                etaSeconds, etaSeconds + CREW_TURNOUT_BUFFER_SECONDS, acceptedAt,
                etaSeconds + CREW_TURNOUT_BUFFER_SECONDS, distanceKm, distanceKm,
                trafficRoute.trafficSource(), trafficRoute.trafficDelaySeconds(),
                trafficRoute.noTrafficDurationSeconds(), trafficRoute.trafficLevel(),
                objectMapper.writeValueAsString(trafficRoute.trafficSegments()), acceptedAt,
                appProperties.isExtendedEta(etaSeconds, distanceKm),
                appProperties.getDemoSimSpeedMultiplier(),
                firstCoordinate[1], firstCoordinate[0], objectMapper.writeValueAsString(routeCoordinates), requestId);
        if (updated != 1) {
            DispatchOutcome latest = findOutcomeForRequest(requestId);
            if (latest != null && latest.assigned()) {
                return withWorkflowStatus(latest);
            }
            throw new IllegalStateException("The request changed while the hospital was accepting it");
        }
        return new DispatchOutcome(outcome.requestId(), outcome.assignmentId(), false, true,
                outcome.preemptedRequestId(), outcome.linkedBloodRequestId(), "ACCEPTED",
                outcome.unitId(), outcome.targetFacilityId(), outcome.leg1(), outcome.leg2(),
                outcome.scorecard(), outcome.message());
    }

    private TrafficEndpoints loadTrafficEndpoints(long requestId) {
        TrafficEndpoints endpoints = jdbcTemplate.query(
                "SELECT hospital_lat, hospital_lng, patient_lat, patient_lng " +
                        "FROM dispatch_requests WHERE id = ?",
                resultSet -> resultSet.next()
                        ? new TrafficEndpoints(
                        nullableDouble(resultSet, "hospital_lat"),
                        nullableDouble(resultSet, "hospital_lng"),
                        nullableDouble(resultSet, "patient_lat"),
                        nullableDouble(resultSet, "patient_lng"))
                        : null,
                requestId);
        if (endpoints == null || endpoints.hospitalLat() == null || endpoints.hospitalLng() == null
                || endpoints.patientLat() == null || endpoints.patientLng() == null) {
            throw new IllegalStateException("Patient or hospital coordinates are missing from the dispatch");
        }
        return endpoints;
    }

    private static List<double[]> databaseRouteCoordinates(TrafficRoute route) {
        List<double[]> coordinates = route.routeCoords().stream()
                .map(point -> new double[]{point.get(1), point.get(0)})
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        return ensureStagingPath(coordinates);
    }

    private static TrafficRoute ensureUsableTrafficRoute(
            TrafficRoute route, double originLat, double originLng, double destinationLat, double destinationLng) {
        if (route == null) throw new IllegalStateException("The traffic route could not be calculated");
        List<List<Double>> coordinates = route.routeCoords();
        if (coordinates != null && coordinates.size() >= 2
                && coordinates.stream().allMatch(point -> point != null && point.size() >= 2
                        && point.get(0) != null && point.get(1) != null
                        && Double.isFinite(point.get(0)) && Double.isFinite(point.get(1)))) {
            int distanceMeters = Math.max(1, route.distanceMeters());
            int liveSeconds = Math.max(1, route.liveDurationSeconds());
            int noTrafficSeconds = Math.max(1, route.noTrafficDurationSeconds());
            return new TrafficRoute(coordinates, distanceMeters, liveSeconds, noTrafficSeconds,
                    route.historicDurationSeconds(), Math.max(0, route.trafficDelaySeconds()),
                    route.trafficLevel() == null ? "UNKNOWN" : route.trafficLevel(),
                    route.trafficSource() == null ? "ESTIMATED_IST_PROFILE" : route.trafficSource(),
                    route.trafficSegments() == null ? List.of() : route.trafficSegments());
        }
        double distanceMeters = haversineMeters(originLat, originLng, destinationLat, destinationLng);
        int safeDistance = (int) Math.max(1, Math.ceil(distanceMeters));
        int safeDuration = Math.max(1, (int) Math.ceil(distanceMeters / 8.0));
        return new TrafficRoute(List.of(List.of(originLat, originLng), List.of(destinationLat, destinationLng)),
                safeDistance, safeDuration, safeDuration, safeDuration, 0, "UNKNOWN",
                "STRAIGHT_LINE_FALLBACK", List.of());
    }

    private static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double firstLat = Math.toRadians(lat1);
        double secondLat = Math.toRadians(lat2);
        double deltaLat = secondLat - firstLat;
        double deltaLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(deltaLat / 2) * Math.sin(deltaLat / 2)
                + Math.cos(firstLat) * Math.cos(secondLat)
                * Math.sin(deltaLng / 2) * Math.sin(deltaLng / 2);
        return 6_371_000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private DispatchOutcome acceptDynamicHospitalRequest(
            RequestRow request,
            HospitalAssignment requestedAssignment,
            TrafficRoute trafficRoute) {
        long requestId = request.id();
        DispatchOutcome outcome = transactionTemplate.execute(transactionStatus -> {
            DynamicHospitalRequest routing = jdbcTemplate.query(
                    "SELECT workflow_status, ambulance_id, hospital_id, hospital_name, hospital_phone, " +
                            "hospital_lat, hospital_lng, " +
                            "hospital_distance_km, route_coords_json, patient_lat, patient_lng " +
                            "FROM dispatch_requests WHERE id = ? ORDER BY id FOR UPDATE",
                    resultSet -> resultSet.next()
                            ? new DynamicHospitalRequest(
                                    resultSet.getString("workflow_status"),
                                    nullableInt(resultSet, "ambulance_id"),
                                    nullableInt(resultSet, "hospital_id"),
                                    resultSet.getString("hospital_name"),
                                    resultSet.getString("hospital_phone"),
                                    nullableDouble(resultSet, "hospital_lat"),
                                    nullableDouble(resultSet, "hospital_lng"),
                                    nullableDouble(resultSet, "hospital_distance_km"),
                                    resultSet.getString("route_coords_json"),
                                    nullableDouble(resultSet, "patient_lat"),
                                    nullableDouble(resultSet, "patient_lng"))
                            : null,
                    requestId);
            if (routing == null) {
                throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
            }
            if (!"REQUESTED".equals(routing.workflowStatus()) && !"ESCALATED".equals(routing.workflowStatus())) {
                if (routing.ambulanceId() != null && Set.of(
                        "ACCEPTED", "DISPATCHED", "ARRIVING", "ARRIVED", "COMPLETED")
                        .contains(routing.workflowStatus())) {
                    return new DispatchOutcome(requestId, null, false, true, null, null,
                            routing.workflowStatus(), routing.ambulanceId(), routing.hospitalId(),
                            null, null, null, "This request has already been accepted.");
                }
                throw new IllegalStateException("This request is no longer waiting for hospital acceptance");
            }
            if (routing.hospitalLat() == null || routing.hospitalLng() == null
                    || routing.patientLat() == null || routing.patientLng() == null) {
                throw new IllegalStateException("Patient or hospital coordinates are missing from the dispatch");
            }

            List<DynamicUnit> availableUnits = jdbcTemplate.query(
                    "SELECT id, call_sign, unit_class, driver_name, driver_phone, nurse_name, station_facility_id " +
                            "FROM fleet_units WHERE status = 'IDLE' AND unit_class IN ('ALS_AMB', 'BLS_AMB') " +
                            "ORDER BY id FOR UPDATE",
                    (resultSet, rowNumber) -> new DynamicUnit(
                            resultSet.getInt("id"),
                            resultSet.getString("call_sign"),
                            resultSet.getString("unit_class"),
                            resultSet.getString("driver_name"),
                            resultSet.getString("driver_phone"),
                            resultSet.getString("nurse_name"),
                            nullableInt(resultSet, "station_facility_id")));
            Enums.UnitClass requiredClass = requestedAmbulanceClass(request);
            DynamicUnit unit;
            if (requestedAssignment != null && requestedAssignment.ambulanceId() != null) {
                unit = availableUnits.stream()
                        .filter(candidate -> candidate.id() == requestedAssignment.ambulanceId())
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException(
                                "The selected ambulance is no longer available"));
            } else {
                unit = preferredDynamicUnit(availableUnits, requiredClass, routing.hospitalId());
                if (unit == null && canUseBlsFallback(request, requiredClass, availableUnits)) {
                    unit = preferredDynamicUnit(availableUnits, Enums.UnitClass.BLS_AMB, routing.hospitalId());
                }
                if (unit == null) {
                    throw new IllegalStateException("No eligible ALS ambulance is currently available");
                }
            }
            if (unit == null) {
                throw new IllegalStateException("No eligible ambulance is currently available");
            }
            boolean blsFallback = "BLS_AMB".equals(unit.unitClass())
                    && canUseBlsFallback(request, requiredClass, availableUnits);
            if (!requiredClass.name().equals(unit.unitClass()) && !blsFallback) {
                throw new IllegalStateException("Select an available "
                        + (requiredClass == Enums.UnitClass.ALS_AMB ? "ALS" : "BLS")
                        + " ambulance for this request");
            }

            String hospitalName = nonBlank(routing.hospitalName(), null);
            if (hospitalName == null) {
                throw new IllegalStateException("The selected destination hospital could not be loaded");
            }
            List<double[]> routeCoordinates = databaseRouteCoordinates(trafficRoute);
            double distanceKm = Math.max(0.01, trafficRoute.distanceMeters() / 1000.0);
            int etaSeconds = Math.max(1, trafficRoute.liveDurationSeconds());
            Timestamp acceptedAt = Timestamp.from(Instant.now());
            double[] firstCoordinate = routeCoordinates.get(0);
            String ambulanceType = "ALS_AMB".equals(unit.unitClass()) ? "ALS" : "BLS";
            String driverName = nonBlank(requestedAssignment == null ? null : requestedAssignment.driverName(),
                    nonBlank(unit.driverName(), "Assigned response crew"));
            String driverPhone = nonBlank(requestedAssignment == null ? null : requestedAssignment.driverPhone(),
                    unit.driverPhone());
            String nurseName = nonBlank(requestedAssignment == null ? null : requestedAssignment.nurseName(),
                    nonBlank(unit.nurseName(), "On-duty paramedic"));

            int unitChanged = jdbcTemplate.update(
                    "UPDATE fleet_units SET status = 'EN_ROUTE_PICKUP' WHERE id = ? AND status = 'IDLE'",
                    unit.id());
            if (unitChanged != 1) {
                throw new IllegalStateException("The selected ambulance is no longer available");
            }
            int requestChanged = jdbcTemplate.update(
                    "UPDATE dispatch_requests SET workflow_status = 'ACCEPTED', status = 'ACCEPTED', " +
                            "assigned_at = COALESCE(assigned_at, ?), accepted_at = ?, dispatched_at = NULL, " +
                            "hospital_name = ?, hospital_phone = ?, ambulance_id = ?, vehicle_number = ?, " +
                            "ambulance_type = ?, driver_name = ?, driver_phone = ?, nurse_name = ?, " +
                            "initial_eta_seconds = ?, remaining_eta_seconds = ?, " +
                            "estimated_arrival_at = DATE_ADD(?, INTERVAL ? SECOND), distance_km = ?, " +
                            "remaining_distance_km = ?, traffic_source = ?, traffic_delay_seconds = ?, " +
                            "no_traffic_eta_seconds = ?, traffic_level = ?, traffic_segments_json = ?, " +
                            "last_traffic_refresh_at = ?, extended_eta_flag = ?, sim_speed_multiplier = ?, " +
                            "ambulance_lat = ?, ambulance_lng = ?, route_progress = 0, route_coords_json = ? " +
                            "WHERE id = ? AND workflow_status IN ('REQUESTED', 'ESCALATED')",
                    acceptedAt, acceptedAt, hospitalName, routing.hospitalPhone(),
                    unit.id(), unit.callSign(), ambulanceType, driverName, driverPhone, nurseName,
                    etaSeconds, etaSeconds + CREW_TURNOUT_BUFFER_SECONDS, acceptedAt,
                    etaSeconds + CREW_TURNOUT_BUFFER_SECONDS, distanceKm, distanceKm,
                    trafficRoute.trafficSource(), trafficRoute.trafficDelaySeconds(),
                    trafficRoute.noTrafficDurationSeconds(), trafficRoute.trafficLevel(),
                    objectMapper.writeValueAsString(trafficRoute.trafficSegments()), acceptedAt,
                    appProperties.isExtendedEta(etaSeconds, distanceKm),
                    appProperties.getDemoSimSpeedMultiplier(),
                    firstCoordinate[1], firstCoordinate[0], objectMapper.writeValueAsString(routeCoordinates),
                    requestId);
            if (requestChanged != 1) {
                throw new IllegalStateException("The request changed while the hospital was accepting it");
            }
            return new DispatchOutcome(requestId, null, false, true, null, null,
                    "ACCEPTED", unit.id(), routing.hospitalId(), null, null, null,
                    "Ambulance accepted and auto-GPS tracking started.");
        });
        if (outcome == null) {
            throw new IllegalStateException("The hospital dispatch could not be accepted");
        }
        return outcome;
    }

    private static DynamicUnit preferredDynamicUnit(
            List<DynamicUnit> availableUnits,
            Enums.UnitClass unitClass,
            Integer hospitalId) {
        return availableUnits.stream()
                .filter(unit -> unitClass.name().equals(unit.unitClass()))
                .sorted(Comparator
                        .comparing((DynamicUnit unit) -> !Objects.equals(unit.stationFacilityId(), hospitalId))
                        .thenComparingInt(DynamicUnit::id))
                .findFirst()
                .orElse(null);
    }

    private static boolean canUseBlsFallback(
            RequestRow request,
            Enums.UnitClass requiredClass,
            List<DynamicUnit> availableUnits) {
        return requiredClass == Enums.UnitClass.ALS_AMB
                && request.requestType() == Enums.RequestType.EMERGENCY
                && request.priorityTier() == Enums.PriorityTier.P1
                && availableUnits.stream().noneMatch(unit -> "ALS_AMB".equals(unit.unitClass()));
    }

    public String escalateHospitalRequest(long requestId, String simRunId, double simClockMin) {
        EscalationRequest request = jdbcTemplate.query(
                "SELECT workflow_status, origin_junction_id, dest_facility_id, req_bed_type, " +
                        "patient_lat, patient_lng FROM dispatch_requests WHERE id = ?",
                resultSet -> resultSet.next()
                        ? new EscalationRequest(
                        resultSet.getString("workflow_status"),
                        resultSet.getInt("origin_junction_id"),
                        nullableInt(resultSet, "dest_facility_id"),
                        resultSet.getString("req_bed_type"),
                        nullableDouble(resultSet, "patient_lat"),
                        nullableDouble(resultSet, "patient_lng"))
                        : null,
                requestId);
        if (request == null || (!"REQUESTED".equals(request.workflowStatus())
                && !"ESCALATED".equals(request.workflowStatus()))) {
            throw new IllegalStateException("Only a waiting request can be declined or escalated");
        }

        NearbyFacilityItem nextHospital = request.patientLat() == null || request.patientLng() == null
                ? null
                : findNearbyFacilities(request.patientLat(), request.patientLng(), "emergency",
                        request.bedType(), null).stream()
                .filter(facility -> facility.facilityType() == Enums.FacilityType.HOSPITAL)
                .filter(facility -> request.hospitalId() == null || facility.facilityId() != request.hospitalId())
                .filter(facility -> distanceKm(
                        request.patientLat(), request.patientLng(), facility.lat(), facility.lng()) <= 50.0)
                .findFirst().orElse(null);
        if (nextHospital == null) {
            WorkflowTransition transition = transitionWaitingRequest(
                    requestId, request.workflowStatus(),
                    "UPDATE dispatch_requests SET workflow_status = 'DECLINED', " +
                            "last_escalated_at = UTC_TIMESTAMP(3), status = 'DECLINED' " +
                            "WHERE id = ? AND workflow_status = ?",
                    requestId, request.workflowStatus());
            if (transition.updatedRows() != 1) {
                return workflowStatus(requestId);
            }
            logEvent(simRunId, simClockMin, "HOSPITAL_DECLINED", requestId, null,
                    Map.of("escalatedToControlRoom", true));
            return "DECLINED";
        }
        WorkflowTransition transition = transitionWaitingRequest(
                requestId, request.workflowStatus(),
                "UPDATE dispatch_requests SET workflow_status = 'ESCALATED', hospital_id = ?, " +
                        "hospital_name = ?, hospital_phone = ?, hospital_place_id = NULL, " +
                        "hospital_source = 'CITY_GRAPH', hospital_lat = ?, hospital_lng = ?, " +
                        "hospital_distance_km = ?, hospital_eta_seconds = ?, route_coords_json = ?, " +
                        "dest_facility_id = ?, " +
                        "last_escalated_at = UTC_TIMESTAMP(3) WHERE id = ? AND workflow_status = ?",
                nextHospital.facilityId(), nextHospital.name(), nextHospital.phone(),
                nextHospital.lat(), nextHospital.lng(),
                distanceKm(request.patientLat(), request.patientLng(), nextHospital.lat(), nextHospital.lng()),
                (int) Math.ceil(nextHospital.route().etaMins() * 60),
                objectMapper.writeValueAsString(hospitalRoute(
                        null, nextHospital.lat(), nextHospital.lng(), request.patientLat(), request.patientLng())),
                nextHospital.facilityId(), requestId, request.workflowStatus());
        if (transition.updatedRows() != 1) {
            return workflowStatus(requestId);
        }
        logEvent(simRunId, simClockMin, "HOSPITAL_ESCALATED", requestId, null,
                Map.of("hospitalId", nextHospital.facilityId(), "hospitalName", nextHospital.name()));
        return "ESCALATED";
    }

    public String handoffEscalatedRequestToControlRoom(long requestId, String simRunId, double simClockMin) {
        WorkflowTransition transition = transitionWaitingRequest(
                requestId, "ESCALATED",
                "UPDATE dispatch_requests SET workflow_status = 'DECLINED', " +
                        "last_escalated_at = UTC_TIMESTAMP(3), " +
                        "status = 'DECLINED' " +
                        "WHERE id = ? AND workflow_status = 'ESCALATED' AND " +
                        "COALESCE(last_escalated_at, requested_at) <= " +
                        "DATE_SUB(UTC_TIMESTAMP(3), INTERVAL " +
                        appProperties.getHospitalResponseTimeoutSeconds() + " SECOND)",
                requestId);
        if (transition.updatedRows() != 1) {
            return workflowStatus(requestId);
        }
        logEvent(simRunId, simClockMin, "HOSPITAL_DECLINED", requestId, null,
                Map.of("escalatedToControlRoom", true));
        return "DECLINED";
    }

    public void advanceHospitalRequest(long requestId, String nextStatus) {
        if (!Set.of("ARRIVED", "EN_ROUTE_TO_HOSPITAL", "HOSPITAL_ARRIVED", "COMPLETED").contains(nextStatus)) {
            throw new IllegalArgumentException("Unsupported dispatch lifecycle transition");
        }
        Timestamp now = Timestamp.from(Instant.now());
        Boolean releaseRoute = transactionTemplate.execute(transactionStatus -> {
            HospitalCompletionState request = jdbcTemplate.query("SELECT workflow_status, ambulance_id, dest_facility_id, " +
                            "hospital_lat, hospital_lng " +
                            "FROM dispatch_requests WHERE id = ? ORDER BY id FOR UPDATE",
                    rs -> rs.next() ? new HospitalCompletionState(rs.getString("workflow_status"),
                            nullableInt(rs, "ambulance_id"), nullableInt(rs, "dest_facility_id"),
                            nullableDouble(rs, "hospital_lat"), nullableDouble(rs, "hospital_lng")) : null, requestId);
            if (request == null) {
                throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
            }
            if ("ARRIVED".equals(nextStatus) && Set.of("DISPATCHED", "ARRIVING").contains(request.workflowStatus())) {
                int updated = jdbcTemplate.update("UPDATE dispatch_requests SET workflow_status = 'ARRIVED', " +
                                "status = 'ARRIVED', arrived_at = COALESCE(arrived_at, ?), " +
                                "ambulance_lat = COALESCE(patient_lat, ambulance_lat), " +
                                "ambulance_lng = COALESCE(patient_lng, ambulance_lng), remaining_eta_seconds = 0, " +
                                "remaining_distance_km = 0, route_progress = 1 " +
                                "WHERE id = ? AND workflow_status = ?",
                        now, requestId, request.workflowStatus());
                if (updated != 1) throw new IllegalStateException("The dispatch changed before pickup could be marked");
                return false;
            }
            if ("HOSPITAL_ARRIVED".equals(nextStatus) && "EN_ROUTE_TO_HOSPITAL".equals(request.workflowStatus())) {
                int updated = jdbcTemplate.update("UPDATE dispatch_requests SET workflow_status = 'HOSPITAL_ARRIVED', " +
                                "status = 'HOSPITAL_ARRIVED', hospital_arrived_at = COALESCE(hospital_arrived_at, ?), " +
                                "ambulance_lat = COALESCE(hospital_lat, ambulance_lat), " +
                                "ambulance_lng = COALESCE(hospital_lng, ambulance_lng), remaining_eta_seconds = 0, " +
                                "remaining_distance_km = 0, route_progress = 1 " +
                                "WHERE id = ? AND workflow_status = 'EN_ROUTE_TO_HOSPITAL'",
                        now, requestId);
                if (updated != 1) throw new IllegalStateException("The dispatch changed before arrival could be marked");
                return false;
            }
            if ("EN_ROUTE_TO_HOSPITAL".equals(nextStatus) && "ARRIVED".equals(request.workflowStatus())) {
                if (request.ambulanceId() == null || !lockUnitRows(List.of(request.ambulanceId()))) {
                    throw new IllegalStateException("The ambulance is changing state; try again");
                }
                BoardingRoute boarding = jdbcTemplate.query(
                        "SELECT hospital_lat, hospital_lng, patient_lat, patient_lng " +
                                "FROM dispatch_requests WHERE id = ?",
                        rs -> rs.next() ? new BoardingRoute(rs.getDouble("hospital_lat"), rs.getDouble("hospital_lng"),
                                rs.getDouble("patient_lat"), rs.getDouble("patient_lng")) : null,
                        requestId);
                if (boarding == null) throw new IllegalStateException("The destination route is unavailable");
                TrafficRoute homeboundRoute = trafficRoutingService.route(boarding.patientLat(), boarding.patientLng(),
                        boarding.hospitalLat(), boarding.hospitalLng());
                List<double[]> homebound = databaseRouteCoordinates(homeboundRoute);
                double homeboundDistanceKm = Math.max(0.01, homeboundRoute.distanceMeters() / 1000.0);
                int etaSeconds = Math.max(300, homeboundRoute.liveDurationSeconds());
                int updated = jdbcTemplate.update(
                        "UPDATE dispatch_requests SET workflow_status = 'EN_ROUTE_TO_HOSPITAL', " +
                                "status = 'EN_ROUTE_TO_HOSPITAL', boarded_at = ?, dispatched_at = COALESCE(dispatched_at, ?), " +
                                "initial_eta_seconds = ?, remaining_eta_seconds = ?, hospital_eta_seconds = ?, " +
                                "estimated_arrival_at = DATE_ADD(?, INTERVAL ? SECOND), distance_km = ?, " +
                                "hospital_distance_km = ?, remaining_distance_km = ?, route_coords_json = ?, route_progress = 0, " +
                                "ambulance_lat = patient_lat, ambulance_lng = patient_lng, " +
                                "traffic_source = ?, traffic_delay_seconds = ?, no_traffic_eta_seconds = ?, " +
                                "traffic_level = ?, traffic_segments_json = ?, last_traffic_refresh_at = ? " +
                                "WHERE id = ? AND workflow_status = 'ARRIVED'",
                        now, now, etaSeconds, etaSeconds, etaSeconds, now, etaSeconds,
                        homeboundDistanceKm, homeboundDistanceKm, homeboundDistanceKm,
                        objectMapper.writeValueAsString(homebound), homeboundRoute.trafficSource(),
                        homeboundRoute.trafficDelaySeconds(), homeboundRoute.noTrafficDurationSeconds(),
                        homeboundRoute.trafficLevel(), objectMapper.writeValueAsString(homeboundRoute.trafficSegments()),
                        now, requestId);
                if (updated != 1) throw new IllegalStateException("The dispatch changed before boarding was confirmed");
                jdbcTemplate.update("UPDATE fleet_units SET status = 'EN_ROUTE_DEST' WHERE id = ?", request.ambulanceId());
                return false;
            }
            if (!("COMPLETED".equals(nextStatus) && "HOSPITAL_ARRIVED".equals(request.workflowStatus())
                    || "COMPLETED".equals(nextStatus) && "ARRIVED".equals(request.workflowStatus())
                    || "COMPLETED".equals(nextStatus) && "EN_ROUTE_TO_HOSPITAL".equals(request.workflowStatus()))) {
                throw new IllegalStateException("Dispatch status cannot advance from "
                        + request.workflowStatus() + " to " + nextStatus);
            }
            if (request.ambulanceId() != null && !lockUnitRows(List.of(request.ambulanceId()))) {
                throw new IllegalStateException("The ambulance is changing state; try again");
            }

            int updated = jdbcTemplate.update("UPDATE dispatch_requests SET workflow_status = 'COMPLETED', " +
                            "status = 'COMPLETED', completed_at = COALESCE(completed_at, ?) " +
                            "WHERE id = ? AND workflow_status = ?", now, requestId, request.workflowStatus());
            if (updated != 1) {
                throw new IllegalStateException("The dispatch changed before its status could be updated");
            }
            if (request.ambulanceId() != null) {
                Integer hospitalJunctionId = request.destFacilityId() == null ? null : jdbcTemplate.query(
                        "SELECT junction_id FROM facilities WHERE id = ?",
                        resultSet -> resultSet.next() ? nullableInt(resultSet, "junction_id") : null,
                        request.destFacilityId());
                if (hospitalJunctionId == null && request.hospitalLat() != null && request.hospitalLng() != null) {
                    hospitalJunctionId = nearestJunctionId(request.hospitalLat(), request.hospitalLng());
                }
                jdbcTemplate.update(
                        "UPDATE fleet_units SET status = 'IDLE', current_junction_id = COALESCE(?, current_junction_id) " +
                                "WHERE id = ?",
                        hospitalJunctionId, request.ambulanceId());
            }
            if ("COMPLETED".equals(nextStatus)) {
                jdbcTemplate.update(
                        "UPDATE dispatch_requests SET payment_status = COALESCE(payment_status, 'PENDING'), " +
                                "demo_fare_base_inr = COALESCE(demo_fare_base_inr, ?), " +
                                "demo_fare_per_km_inr = COALESCE(demo_fare_per_km_inr, ?), " +
                                "demo_fare_total_inr = COALESCE(demo_fare_total_inr, " +
                                "ROUND(? + COALESCE(distance_km, 0) * ?)) WHERE id = ?",
                        appProperties.getDemoFareBaseInr(), appProperties.getDemoFarePerKmInr(),
                        appProperties.getDemoFareBaseInr(), appProperties.getDemoFarePerKmInr(), requestId);
                consumeHoldsForRequest(requestId);
            }
            return true;
        });
        if (Boolean.TRUE.equals(releaseRoute)) {
            releaseActiveEdgesForRequest(requestId);
        }
    }

    /** Applies one ambulance GPS sample. Demo route completion calls this same state transition helper. */
    public String recordHospitalVehicleLocation(long requestId, double latitude, double longitude,
                                                double speedKmh, boolean routeComplete) {
        if (!Double.isFinite(latitude) || Math.abs(latitude) > 90 || !Double.isFinite(longitude)
                || Math.abs(longitude) > 180 || !Double.isFinite(speedKmh) || speedKmh < 0 || speedKmh > 250) {
            throw new IllegalArgumentException("A valid ambulance GPS position and speed are required");
        }
        Timestamp now = Timestamp.from(Instant.now());
        String result = transactionTemplate.execute(status -> {
            GpsDispatchState dispatch = jdbcTemplate.query(
                    "SELECT dr.workflow_status, dr.movement_condition_since_at, dr.patient_lat, dr.patient_lng, " +
                            "dr.hospital_lat, dr.hospital_lng, j.lat AS origin_lat, j.lng AS origin_lng " +
                            "FROM dispatch_requests dr JOIN junctions j ON j.id = dr.origin_junction_id " +
                            "WHERE dr.id = ? FOR UPDATE",
                    rs -> rs.next() ? new GpsDispatchState(rs.getString("workflow_status"),
                            rs.getTimestamp("movement_condition_since_at"), nullableDouble(rs, "patient_lat"),
                            nullableDouble(rs, "patient_lng"), nullableDouble(rs, "hospital_lat"),
                            nullableDouble(rs, "hospital_lng"), rs.getDouble("origin_lat"),
                            rs.getDouble("origin_lng")) : null, requestId);
            if (dispatch == null) throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
            String current = dispatch.workflowStatus();
            boolean qualifies;
            boolean arrival = false;
            String next = current;
            if ("ACCEPTED".equals(current)) {
                qualifies = metersBetween(latitude, longitude, dispatch.originLat(), dispatch.originLng()) > 50 && speedKmh > 10;
                next = "DISPATCHED";
            } else if (Set.of("DISPATCHED", "ARRIVING").contains(current)) {
                qualifies = routeComplete || dispatch.patientLat() != null && dispatch.patientLng() != null
                        && metersBetween(latitude, longitude, dispatch.patientLat(), dispatch.patientLng()) <= 75 && speedKmh < 5;
                arrival = true;
                next = "ARRIVED";
            } else if ("ARRIVED".equals(current)) {
                qualifies = dispatch.patientLat() != null && dispatch.patientLng() != null
                        && metersBetween(latitude, longitude, dispatch.patientLat(), dispatch.patientLng()) > 90 && speedKmh > 12;
                next = "EN_ROUTE_TO_HOSPITAL";
            } else if ("EN_ROUTE_TO_HOSPITAL".equals(current)) {
                qualifies = routeComplete || dispatch.hospitalLat() != null && dispatch.hospitalLng() != null
                        && metersBetween(latitude, longitude, dispatch.hospitalLat(), dispatch.hospitalLng()) <= 100 && speedKmh < 5;
                arrival = true;
                next = "HOSPITAL_ARRIVED";
            } else {
                jdbcTemplate.update("UPDATE dispatch_requests SET ambulance_lat = ?, ambulance_lng = ?, " +
                                "movement_condition_since_at = NULL WHERE id = ?", latitude, longitude, requestId);
                return current;
            }

            Timestamp conditionSince = dispatch.conditionSince();
            boolean immediateRouteArrival = routeComplete && arrival;
            if (!qualifies) {
                jdbcTemplate.update("UPDATE dispatch_requests SET ambulance_lat = ?, ambulance_lng = ?, " +
                                "movement_condition_since_at = NULL WHERE id = ?", latitude, longitude, requestId);
                return current;
            }
            if (!immediateRouteArrival && (conditionSince == null
                    || Duration.between(conditionSince.toInstant(), now.toInstant()).toSeconds() < 5)) {
                jdbcTemplate.update("UPDATE dispatch_requests SET ambulance_lat = ?, ambulance_lng = ?, " +
                                "movement_condition_since_at = COALESCE(movement_condition_since_at, ?) WHERE id = ?",
                        latitude, longitude, now, requestId);
                return current;
            }
            if ("ARRIVED".equals(next)) {
                jdbcTemplate.update("UPDATE dispatch_requests SET workflow_status = ?, status = ?, arrived_at = ?, " +
                                "ambulance_lat = ?, ambulance_lng = ?, remaining_eta_seconds = 0, " +
                                "remaining_distance_km = 0, route_progress = 1, movement_condition_since_at = NULL " +
                                "WHERE id = ? AND workflow_status = ?",
                        next, next, now, latitude, longitude, requestId, current);
            } else if ("HOSPITAL_ARRIVED".equals(next)) {
                jdbcTemplate.update("UPDATE dispatch_requests SET workflow_status = ?, status = ?, hospital_arrived_at = ?, " +
                                "ambulance_lat = ?, ambulance_lng = ?, remaining_eta_seconds = 0, " +
                                "remaining_distance_km = 0, route_progress = 1, movement_condition_since_at = NULL " +
                                "WHERE id = ? AND workflow_status = ?",
                        next, next, now, latitude, longitude, requestId, current);
            } else if ("DISPATCHED".equals(next)) {
                jdbcTemplate.update("UPDATE dispatch_requests SET workflow_status = ?, status = ?, dispatched_at = " +
                                "COALESCE(dispatched_at, ?), ambulance_lat = ?, ambulance_lng = ?, " +
                                "movement_condition_since_at = NULL WHERE id = ? AND workflow_status = ?",
                        next, next, now, latitude, longitude, requestId, current);
            } else if ("EN_ROUTE_TO_HOSPITAL".equals(next)) {
                jdbcTemplate.update("UPDATE dispatch_requests SET ambulance_lat = ?, ambulance_lng = ?, " +
                                "movement_condition_since_at = NULL WHERE id = ? AND workflow_status = ?",
                        latitude, longitude, requestId, current);
                return next;
            } else {
                jdbcTemplate.update("UPDATE dispatch_requests SET ambulance_lat = ?, ambulance_lng = ?, " +
                                "movement_condition_since_at = NULL WHERE id = ? AND workflow_status = ?",
                        latitude, longitude, requestId, current);
                return current;
            }
            return next;
        });
        if ("EN_ROUTE_TO_HOSPITAL".equals(result)) {
            advanceHospitalRequest(requestId, "EN_ROUTE_TO_HOSPITAL");
            return "EN_ROUTE_TO_HOSPITAL";
        }
        return result;
    }

    private static double metersBetween(double lat1, double lng1, double lat2, double lng2) {
        double latDelta = Math.toRadians(lat2 - lat1);
        double lngDelta = Math.toRadians(lng2 - lng1);
        double a = Math.sin(latDelta / 2) * Math.sin(latDelta / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(lngDelta / 2) * Math.sin(lngDelta / 2);
        return 6_371_000 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private Integer nearestJunctionId(double lat, double lng) {
        List<double[]> junctions = jdbcTemplate.query(
                "SELECT id, lat, lng FROM junctions",
                (resultSet, rowNumber) -> new double[]{resultSet.getInt("id"),
                        resultSet.getDouble("lat"), resultSet.getDouble("lng")});
        return junctions.stream()
                .min(Comparator.comparingDouble(point -> distanceKm(lat, lng, point[1], point[2])))
                .map(point -> (int) point[0])
                .orElse(null);
    }

    public void updateHospitalPaymentStatus(long requestId, String paymentStatus) {
        if (!Set.of("PAID_UPI_DEMO", "PAID_CASH", "COVERED_FREE").contains(paymentStatus)) {
            throw new IllegalArgumentException("Unsupported demo payment status");
        }
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            PaymentRequestState request = jdbcTemplate.query(
                    "SELECT workflow_status, payment_status FROM dispatch_requests WHERE id = ? " +
                            "ORDER BY id FOR UPDATE",
                    resultSet -> resultSet.next()
                            ? new PaymentRequestState(resultSet.getString("workflow_status"),
                            resultSet.getString("payment_status"))
                            : null,
                    requestId);
            if (request == null) {
                throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
            }
            if (!"COMPLETED".equals(request.workflowStatus())) {
                throw new IllegalStateException("Payment can only be recorded after the dispatch is completed");
            }
            if (paymentStatus.equals(request.paymentStatus())) {
                return;
            }
            if (request.paymentStatus() != null && !"PENDING".equals(request.paymentStatus())) {
                throw new IllegalStateException("A payment choice has already been recorded for this request");
            }
            int updated = jdbcTemplate.update(
                    "UPDATE dispatch_requests SET payment_status = ?, payment_completed_at = UTC_TIMESTAMP(3) " +
                            "WHERE id = ? AND workflow_status = 'COMPLETED' " +
                            "AND (payment_status IS NULL OR payment_status = 'PENDING')",
                    paymentStatus, requestId);
            if (updated != 1) {
                throw new IllegalStateException("The payment status changed before it could be saved");
            }
        });
    }

    public void updateHospitalSimulationSpeed(long requestId, int multiplier) {
        if (!Set.of(1, 2, 5).contains(multiplier)) {
            throw new IllegalArgumentException("Playback speed must be 1, 2, or 5");
        }
        int updated = jdbcTemplate.update(
                "UPDATE dispatch_requests SET sim_speed_multiplier = ? " +
                "WHERE id = ? AND workflow_status IN ('ACCEPTED', 'DISPATCHED', 'ARRIVING', 'EN_ROUTE_TO_HOSPITAL')",
                multiplier, requestId);
        if (updated == 1) return;
        String status = workflowStatus(requestId);
        if (status == null) {
            throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
        }
        throw new IllegalStateException("Playback speed can only change while an ambulance is en route");
    }

    public void cancelHospitalRequest(long requestId) {
        cancelHospitalRequest(requestId, null);
    }

    public void cancelHospitalRequest(long requestId, String reason) {
        String safeReason = reason == null || reason.isBlank() ? null : reason.trim();
        if (safeReason != null && safeReason.length() > 120) {
            throw new IllegalArgumentException("Cancellation reason must be 120 characters or fewer");
        }
        CancelRequest request = transactionTemplate.execute(status -> {
            List<LockedRequest> locked = jdbcTemplate.query(
                    "SELECT id, status, request_type, priority_tier FROM dispatch_requests " +
                            "WHERE id = ? ORDER BY id FOR UPDATE",
                    (resultSet, rowNumber) -> new LockedRequest(
                            resultSet.getLong("id"), resultSet.getString("status"),
                            Enums.RequestType.valueOf(resultSet.getString("request_type")),
                            Enums.PriorityTier.valueOf(resultSet.getString("priority_tier"))),
                    requestId);
            if (locked.isEmpty()) {
                throw new IllegalArgumentException("Dispatch request " + requestId + " was not found");
            }
            String workflow = workflowStatus(requestId);
            if ("CANCELLED".equals(workflow)) {
                Integer ambulanceId = jdbcTemplate.query(
                        "SELECT ambulance_id FROM dispatch_requests WHERE id = ?",
                        resultSet -> resultSet.next() ? nullableInt(resultSet, "ambulance_id") : null,
                        requestId);
                return new CancelRequest(ambulanceId, workflow);
            }
            if (!Set.of("REQUESTED", "ESCALATED", "DECLINED", "ACCEPTED", "DISPATCHED", "ARRIVING", "ARRIVED")
                    .contains(workflow)) {
                throw new IllegalStateException("This emergency can no longer be cancelled");
            }
            Integer ambulanceId = jdbcTemplate.query(
                    "SELECT ambulance_id FROM dispatch_requests WHERE id = ?",
                    resultSet -> resultSet.next() ? nullableInt(resultSet, "ambulance_id") : null,
                    requestId);
            if (ambulanceId != null && !lockUnitRows(List.of(ambulanceId))) {
                throw new IllegalStateException("The ambulance is changing state; try cancelling again");
            }
            List<HoldRow> holds = readHeldResources(requestId);
            if (!holds.isEmpty()) {
                releaseLockedHolds(requestId, holds, null, false);
            }
            int changed = jdbcTemplate.update(
                    "UPDATE dispatch_requests SET workflow_status = 'CANCELLED', status = 'CANCELLED', " +
                            "cancel_reason = ?, cancelled_at = UTC_TIMESTAMP(3) " +
                            "WHERE id = ? AND workflow_status = ?",
                    safeReason, requestId, workflow);
            if (changed != 1) {
                throw new IllegalStateException("The dispatch changed before it could be cancelled");
            }
            if (ambulanceId != null) {
                jdbcTemplate.update(
                        "UPDATE fleet_units SET status = 'IDLE', current_junction_id = " +
                                "(SELECT origin_junction_id FROM dispatch_requests WHERE id = ?) WHERE id = ?",
                        requestId, ambulanceId);
            }
            return new CancelRequest(ambulanceId, workflow);
        });
        if (request != null && request.ambulanceId() != null) {
            releaseActiveEdgesForRequest(requestId);
        }
    }

    private DispatchOutcome findOutcomeForRequest(long requestId) {
        String key = jdbcTemplate.query(
                "SELECT idempotency_key FROM dispatch_requests WHERE id = ?",
                resultSet -> resultSet.next() ? resultSet.getString("idempotency_key") : null,
                requestId);
        return key == null ? null : findExistingOutcome(key, false);
    }

    public DispatchOutcome findActivePatientRequest(long userId, String phone) {
        Long requestId = jdbcTemplate.query(
                "SELECT id FROM dispatch_requests WHERE (patient_user_id = ? OR patient_contact_phone = ?) " +
                        "AND workflow_status IN ('REQUESTED', 'ESCALATED', 'ACCEPTED', 'DISPATCHED', 'ARRIVING', " +
                        "'ARRIVED', 'EN_ROUTE_TO_HOSPITAL', 'HOSPITAL_ARRIVED') ORDER BY id DESC LIMIT 1",
                resultSet -> resultSet.next() ? resultSet.getLong(1) : null,
                userId, phone);
        return requestId == null ? null : findOutcomeForRequest(requestId);
    }

    private DispatchOutcome withWorkflowStatus(DispatchOutcome outcome) {
        if (outcome.requestId() == null) {
            return outcome;
        }
        String currentStatus = workflowStatus(outcome.requestId());
        return currentStatus == null ? outcome : new DispatchOutcome(
                outcome.requestId(), outcome.assignmentId(), outcome.duplicate(), outcome.assigned(),
                outcome.preemptedRequestId(), outcome.linkedBloodRequestId(), currentStatus,
                outcome.unitId(), outcome.targetFacilityId(), outcome.leg1(), outcome.leg2(),
                outcome.scorecard(), outcome.message());
    }

    private String workflowStatus(long requestId) {
        return jdbcTemplate.query(
                "SELECT workflow_status FROM dispatch_requests WHERE id = ?",
                resultSet -> resultSet.next() ? resultSet.getString("workflow_status") : null,
                requestId);
    }

    private WorkflowTransition transitionWaitingRequest(
            long requestId,
            String expectedWorkflowStatus,
            String updateSql,
            Object... updateArgs) {
        WorkflowTransition transition = transactionTemplate.execute(transactionStatus -> {
            HospitalRequestState request = jdbcTemplate.query(
                    "SELECT workflow_status, ambulance_id, origin_junction_id FROM dispatch_requests " +
                            "WHERE id = ? ORDER BY id FOR UPDATE",
                    resultSet -> resultSet.next()
                            ? new HospitalRequestState(resultSet.getString("workflow_status"),
                            nullableInt(resultSet, "ambulance_id"),
                            resultSet.getInt("origin_junction_id"))
                            : null,
                    requestId);
            if (request == null || !expectedWorkflowStatus.equals(request.workflowStatus())) {
                return new WorkflowTransition(0, null);
            }
            if (request.ambulanceId() != null && !lockUnitRows(List.of(request.ambulanceId()))) {
                throw new IllegalStateException("The ambulance is changing state; try again");
            }
            int updated = jdbcTemplate.update(updateSql, updateArgs);
            if (updated == 1 && request.ambulanceId() != null) {
                jdbcTemplate.update(
                        "UPDATE fleet_units SET status = 'IDLE', current_junction_id = ? WHERE id = ?",
                        request.originJunctionId(), request.ambulanceId());
            }
            return new WorkflowTransition(updated, updated == 1 ? request.ambulanceId() : null);
        });
        if (transition != null && transition.updatedRows() == 1 && transition.ambulanceId() != null) {
            releaseHoldsForRequest(requestId);
            releaseActiveEdgesForRequest(requestId);
        }
        return transition == null ? new WorkflowTransition(0, null) : transition;
    }

    private void releaseActiveEdgesForRequest(long requestId) {
        List<Integer> edges = jdbcTemplate.query(
                "SELECT leg1_path_json, leg2_path_json FROM dispatch_assignments " +
                        "WHERE request_id = ? ORDER BY id DESC LIMIT 1",
                resultSet -> {
                    if (!resultSet.next()) {
                        return List.of();
                    }
                    LinkedHashSet<Integer> routeEdges = new LinkedHashSet<>();
                    collectRouteEdges(resultSet.getString("leg1_path_json"), routeEdges);
                    collectRouteEdges(resultSet.getString("leg2_path_json"), routeEdges);
                    return List.copyOf(routeEdges);
                },
                requestId);
        graphRouterService.releaseActiveEdges(edges);
    }

    private static double distanceKm(double lat1, double lng1, double lat2, double lng2) {
        double latDelta = Math.toRadians(lat2 - lat1);
        double lngDelta = Math.toRadians(lng2 - lng1);
        double a = Math.sin(latDelta / 2) * Math.sin(latDelta / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(lngDelta / 2) * Math.sin(lngDelta / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static List<double[]> hospitalRoute(
            List<List<Double>> coordinates,
            double hospitalLat,
            double hospitalLng,
            double patientLat,
            double patientLng) {
        List<double[]> route = new ArrayList<>();
        if (coordinates != null && coordinates.size() >= 2 && coordinates.size() <= 10_000) {
            for (List<Double> point : coordinates) {
                if (point == null || point.size() < 2 || point.get(0) == null || point.get(1) == null) {
                    route.clear();
                    break;
                }
                double lng = point.get(0);
                double lat = point.get(1);
                if (!Double.isFinite(lat) || !Double.isFinite(lng)
                        || lat < -90 || lat > 90 || lng < -180 || lng > 180) {
                    route.clear();
                    break;
                }
                route.add(new double[]{lng, lat});
            }
        }
        normalizeHospitalRoute(route, hospitalLat, hospitalLng, patientLat, patientLng);
        return ensureStagingPath(route);
    }

    private List<double[]> hospitalRouteFromJson(
            String routeJson,
            double hospitalLat,
            double hospitalLng,
            double patientLat,
            double patientLng) {
        List<double[]> route = new ArrayList<>();
        if (routeJson != null && !routeJson.isBlank()) {
            Object decoded = objectMapper.readValue(routeJson, Object.class);
            if (decoded instanceof List<?> points && points.size() >= 2 && points.size() <= 10_000) {
                for (Object point : points) {
                    if (!(point instanceof List<?> coordinates) || coordinates.size() < 2
                            || !(coordinates.get(0) instanceof Number lng)
                            || !(coordinates.get(1) instanceof Number lat)) {
                        route.clear();
                        break;
                    }
                    route.add(new double[]{lng.doubleValue(), lat.doubleValue()});
                }
            }
        }
        normalizeHospitalRoute(route, hospitalLat, hospitalLng, patientLat, patientLng);
        return route;
    }

    private static void normalizeHospitalRoute(
            List<double[]> route,
            double hospitalLat,
            double hospitalLng,
            double patientLat,
            double patientLng) {
        boolean valid = route.size() >= 2 && route.stream().allMatch(point ->
                Double.isFinite(point[0]) && Double.isFinite(point[1])
                        && point[0] >= -180 && point[0] <= 180 && point[1] >= -90 && point[1] <= 90);
        if (!valid) {
            route.clear();
            route.add(new double[]{hospitalLng, hospitalLat});
            route.add(new double[]{patientLng, patientLat});
            return;
        }
        double[] first = route.get(0);
        double[] last = route.get(route.size() - 1);
        if (distanceKm(last[1], last[0], hospitalLat, hospitalLng)
                < distanceKm(first[1], first[0], hospitalLat, hospitalLng)) {
            java.util.Collections.reverse(route);
        }
        route.set(0, new double[]{hospitalLng, hospitalLat});
        route.set(route.size() - 1, new double[]{patientLng, patientLat});
    }

    private static List<double[]> ensureStagingPath(List<double[]> route) {
        if (route.size() < 2) return route;
        double[] destination = route.get(route.size() - 1);
        double[] start = route.get(0);
        if (distanceKm(start[1], start[0], destination[1], destination[0]) < 0.02) {
            start = new double[]{destination[0], Math.min(89.9, destination[1] + 2.0 / 111.32)};
            route.set(0, start);
        }
        if (route.size() >= 5) return route;
        List<double[]> expanded = new ArrayList<>(5);
        for (int point = 0; point < 5; point++) {
            double progress = point / 4.0;
            expanded.add(new double[]{
                    start[0] + (destination[0] - start[0]) * progress,
                    start[1] + (destination[1] - start[1]) * progress,
            });
        }
        return expanded;
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private DispatchOutcome dispatchQueuedRequest(
            long requestId,
            Set<Integer> excludedUnitIds,
            Enums.EngineMode engineMode,
            String simRunId,
            double simClockMin) {
        RequestRow request = loadRequest(requestId);
        if (request == null) {
            throw new IllegalArgumentException("Unknown dispatch request id: " + requestId);
        }
        List<Candidate> candidates = findCandidates(request, excludedUnitIds, engineMode);
        for (Candidate candidate : candidates) {
            AttemptResult attempt = attemptCandidate(request, candidate, engineMode, simRunId, simClockMin);
            if (attempt != null) {
                if (candidate.preemptedRequestId() != null) {
                    graphRouterService.releaseActiveEdges(candidate.preemptedEdgeIds());
                }
                graphRouterService.registerActiveEdges(candidate.activeEdgeIds());
                return new DispatchOutcome(request.id(), attempt.assignmentId(), false, true,
                        attempt.preemptedRequestId(), null, attempt.status(), candidate.unitId(),
                        candidate.targetFacilityId(), candidate.leg1(), candidate.leg2(),
                        candidate.scorecard(), attempt.message());
            }
        }
        return new DispatchOutcome(request.id(), null, false, false, null, null, "QUEUED",
                null, null, null, null, null,
                candidates.isEmpty() ? "No eligible unit and destination are currently available."
                        : "Eligible resources changed during dispatch; the request remains queued.");
    }

    private List<Candidate> findCandidates(
            RequestRow request, Set<Integer> excludedUnitIds, Enums.EngineMode engineMode) {
        if (request.requestType() == Enums.RequestType.EMERGENCY
                || request.requestType() == Enums.RequestType.TRANSFER) {
            return findHospitalCandidates(request, excludedUnitIds, engineMode);
        }
        return findSupplyCandidates(request, excludedUnitIds, engineMode);
    }

    private List<Candidate> findHospitalCandidates(
            RequestRow request, Set<Integer> excludedUnitIds, Enums.EngineMode engineMode) {
        Enums.UnitClass unitClass = requestedAmbulanceClass(request);
        List<UnitCandidate> units = findIdleUnits(unitClass, excludedUnitIds);
        if (units.isEmpty() && request.priorityTier() == Enums.PriorityTier.P1
                && request.requestType() == Enums.RequestType.EMERGENCY
                && unitClass == Enums.UnitClass.ALS_AMB) {
            units = findPreemptibleUnits(request, excludedUnitIds);
            if (units.isEmpty()) {
                units = findIdleUnits(Enums.UnitClass.BLS_AMB, excludedUnitIds);
            }
        }
        if (units.isEmpty()) {
            return List.of();
        }

        String bedColumn = bedColumn(request.reqBedType());
        int requiredTrauma = requiredTraumaLevel(request.priorityTier());
        List<HospitalCandidate> hospitals = jdbcTemplate.query(
                "SELECT f.id, f.name, f.junction_id, f.last_reported_at, hc.trauma_level, " +
                        "hc.icu_beds, hc.general_beds FROM facilities f " +
                        "JOIN hospital_capacity hc ON hc.facility_id = f.id " +
                        "WHERE f.facility_type = 'HOSPITAL' ORDER BY f.id",
                (resultSet, rowNumber) -> mapHospital(resultSet));

        List<HospitalCandidate> eligible = new ArrayList<>();
        List<DisqualifiedCandidate> disqualified = new ArrayList<>();
        Map<Integer, RouteResult> hospitalRoutes = new HashMap<>();
        for (HospitalCandidate hospital : hospitals) {
            if (request.destFacilityId() != null && request.destFacilityId() != hospital.facilityId()) {
                continue;
            }
            RouteResult route = graphRouterService.findRoute(
                    request.originJunctionId(), hospital.junctionId(), engineMode);
            if (!route.reachable()) {
                disqualified.add(new DisqualifiedCandidate(hospital.facilityId(), hospital.name(),
                        Double.MAX_VALUE, "No road route is available"));
                continue;
            }
            hospitalRoutes.put(hospital.facilityId(), route);
            int availableBeds = "icu_beds".equals(bedColumn) ? hospital.icuBeds() : hospital.generalBeds();
            List<String> reasons = new ArrayList<>();
            if (availableBeds <= 0) {
                reasons.add("No available " + bedColumn);
            }
            if (hospital.traumaLevel() < requiredTrauma) {
                reasons.add("Trauma level " + requiredTrauma + " is required");
            }
            if (!reasons.isEmpty()) {
                disqualified.add(new DisqualifiedCandidate(hospital.facilityId(), hospital.name(),
                        route.distanceKm(), String.join("; ", reasons)));
            } else {
                eligible.add(hospital);
            }
        }
        if (eligible.isEmpty()) {
            return List.of();
        }
        eligible.sort(Comparator.comparingDouble(hospital ->
                hospitalRoutes.get(hospital.facilityId()).etaMins()));
        List<Candidate> candidates = new ArrayList<>();
        for (HospitalCandidate hospital : eligible) {
            RouteResult leg2 = hospitalRoutes.get(hospital.facilityId());
            String extraBloodItemCode = request.reqItemCode() != null
                    && request.reqItemCode().startsWith("BLOOD_")
                    ? inventoryItemCode(request.reqItemCode()) : null;
            if (extraBloodItemCode != null
                    && inventoryQuantity(hospital.facilityId(), extraBloodItemCode) <= 0) {
                extraBloodItemCode = null;
            }
            List<DisqualifiedCandidate> closerDisqualified = disqualified.stream()
                    .filter(item -> item.distanceKm() <= leg2.distanceKm())
                    .sorted(Comparator.comparingDouble(DisqualifiedCandidate::distanceKm))
                    .limit(5)
                    .toList();
            double stalenessPenalty = isReportedMoreThan15MinutesOld(hospital.lastReportedAt())
                    ? STALE_HOSPITAL_PENALTY_MINS : 0.0;
            for (UnitCandidate unit : units) {
                RouteResult leg1 = graphRouterService.findRoute(
                        unit.currentJunctionId(), request.originJunctionId(), engineMode);
                if (!leg1.reachable()) {
                    continue;
                }
                double leg1HerdPenalty = routeHerdPenalty(leg1);
                double leg2HerdPenalty = routeHerdPenalty(leg2);
                double herdPenalty = leg1HerdPenalty + leg2HerdPenalty;
                double leg1Mins = Math.max(0.0, leg1.etaMins() - leg1HerdPenalty);
                double leg2Mins = Math.max(0.0, leg2.etaMins() - leg2HerdPenalty);
                double total = leg1Mins + leg2Mins + herdPenalty + stalenessPenalty;
                ExplainableScorecard scorecard = new ExplainableScorecard(
                        unit.unitId(), unit.callSign(), null, hospital.facilityId(), hospital.name(),
                        leg1Mins, leg2Mins, 0.0, herdPenalty, stalenessPenalty, total, null,
                        closerDisqualified);
                candidates.add(new Candidate(unit.unitId(), unit.callSign(), unit.currentJunctionId(),
                        null, hospital.facilityId(), hospital.name(), leg1, leg2, total,
                        bedColumn.equals("icu_beds") ? "ICU_BED" : "GENERAL_BED",
                        null, hospital.facilityId(), extraBloodItemCode,
                        extraBloodItemCode == null ? null : hospital.facilityId(),
                        scorecard, unit.preemptedRequestId(),
                        unit.preemptedEdgeIds(), concatEdges(leg1, leg2), engineMode));
            }
        }
        candidates.sort(Comparator.comparingDouble(Candidate::totalScoreMins)
                .thenComparingInt(Candidate::unitId)
                .thenComparing(candidate -> candidate.targetFacilityId() == null
                        ? Integer.MAX_VALUE : candidate.targetFacilityId()));
        return List.copyOf(candidates);
    }

    private List<Candidate> findSupplyCandidates(
            RequestRow request, Set<Integer> excludedUnitIds, Enums.EngineMode engineMode) {
        if (request.destFacilityId() == null || request.reqItemCode() == null) {
            return List.of();
        }
        String itemCode = inventoryItemCode(request.reqItemCode());
        List<UnitCandidate> units = findIdleUnits(Enums.UnitClass.MED_COURIER, excludedUnitIds);
        if (units.isEmpty()) {
            return List.of();
        }
        Destination destination = jdbcTemplate.query(
                "SELECT id, name, junction_id FROM facilities WHERE id = ?",
                resultSet -> resultSet.next()
                        ? new Destination(resultSet.getInt("id"), resultSet.getString("name"),
                        resultSet.getInt("junction_id")) : null,
                request.destFacilityId());
        if (destination == null) {
            return List.of();
        }

        boolean fixedBloodSource = request.requestType() == Enums.RequestType.BLOOD_STAT;
        String sourceJunctionFilter = fixedBloodSource ? " AND f.junction_id = ?" : "";
        List<Object> sourceArgs = new ArrayList<>();
        sourceArgs.add(itemCode);
        sourceArgs.add(request.coldChainRequired());
        if (fixedBloodSource) {
            sourceArgs.add(request.originJunctionId());
        }
        List<SupplySource> sources = jdbcTemplate.query(
                "SELECT f.id, f.name, f.junction_id, h.avg_prep_mins, h.has_cold_chain, i.qty_available " +
                        "FROM facilities f JOIN supply_hubs h ON h.facility_id = f.id " +
                        "JOIN supply_inventory i ON i.facility_id = f.id " +
                        "WHERE i.item_code = ? AND i.qty_available > 0 " +
                        "AND (? = FALSE OR h.has_cold_chain = TRUE)" + sourceJunctionFilter + " " +
                        "ORDER BY f.id",
                (resultSet, rowNumber) -> new SupplySource(
                        resultSet.getInt("id"), resultSet.getString("name"),
                        resultSet.getInt("junction_id"), resultSet.getDouble("avg_prep_mins"),
                        resultSet.getBoolean("has_cold_chain"), resultSet.getInt("qty_available")),
                sourceArgs.toArray());
        List<Candidate> candidates = new ArrayList<>();
        for (SupplySource source : sources) {
            RouteResult destinationLeg = graphRouterService.findRoute(
                    source.junctionId(), destination.junctionId(), engineMode);
            if (!destinationLeg.reachable()) {
                continue;
            }
            for (UnitCandidate unit : units) {
                RouteResult sourceLeg = graphRouterService.findRoute(
                        unit.currentJunctionId(), source.junctionId(), engineMode);
                if (!sourceLeg.reachable()) {
                    continue;
                }
                double prepWait = Math.max(0.0, source.avgPrepMins() - sourceLeg.etaMins());
                double total = logisticsService.computeSupplyEtaMins(
                        sourceLeg.etaMins(), source.avgPrepMins(), destinationLeg.etaMins());
                double herdPenalty = routeHerdPenalty(sourceLeg) + routeHerdPenalty(destinationLeg);
                ExplainableScorecard scorecard = new ExplainableScorecard(
                        unit.unitId(), unit.callSign(), source.facilityId(), destination.facilityId(),
                        destination.name(), sourceLeg.etaMins(), destinationLeg.etaMins(), prepWait,
                        herdPenalty, 0.0, total, null, List.of());
                candidates.add(new Candidate(unit.unitId(), unit.callSign(), unit.currentJunctionId(),
                        source.facilityId(), destination.facilityId(), destination.name(),
                        sourceLeg, destinationLeg, total, "INVENTORY", itemCode,
                        source.facilityId(), null, null, scorecard, unit.preemptedRequestId(),
                        unit.preemptedEdgeIds(), concatEdges(sourceLeg, destinationLeg), engineMode));
            }
        }
        candidates.sort(Comparator.comparingDouble(Candidate::totalScoreMins)
                .thenComparingInt(Candidate::unitId)
                .thenComparing(candidate -> candidate.sourceFacilityId() == null
                        ? Integer.MAX_VALUE : candidate.sourceFacilityId()));
        return List.copyOf(candidates);
    }

    private List<UnitCandidate> findIdleUnits(Enums.UnitClass unitClass, Set<Integer> excludedUnitIds) {
        String exclusionSql = excludedUnitIds.isEmpty()
                ? "" : " AND id NOT IN (" + placeholders(excludedUnitIds.size()) + ")";
        Object[] excludedArgs = excludedUnitIds.stream().sorted().toArray();
        Object[] args = new Object[excludedArgs.length + 1];
        args[0] = unitClass.name();
        System.arraycopy(excludedArgs, 0, args, 1, excludedArgs.length);
        return jdbcTemplate.query(
                "SELECT id, call_sign, current_junction_id FROM fleet_units " +
                        "WHERE status = 'IDLE' AND unit_class = ?" + exclusionSql + " ORDER BY id",
                (resultSet, rowNumber) -> new UnitCandidate(
                        resultSet.getInt("id"), resultSet.getString("call_sign"),
                        resultSet.getInt("current_junction_id"), null, List.of()),
                args);
    }

    private List<UnitCandidate> findPreemptibleUnits(
            RequestRow incomingRequest, Set<Integer> excludedUnitIds) {
        if (incomingRequest.priorityTier() != Enums.PriorityTier.P1
                || incomingRequest.requestType() != Enums.RequestType.EMERGENCY) {
            return List.of();
        }
        List<ActiveTransferUnit> activeUnits = jdbcTemplate.query(
                "SELECT u.id, u.call_sign, u.current_junction_id, u.status AS unit_status, " +
                        "dr.id AS active_request_id, dr.priority_tier, dr.request_type " +
                        "FROM fleet_units u JOIN dispatch_assignments da ON da.unit_id = u.id " +
                        "JOIN dispatch_requests dr ON dr.id = da.request_id " +
                        "WHERE u.unit_class = 'ALS_AMB' AND u.status = 'EN_ROUTE_PICKUP' " +
                        "AND dr.priority_tier = 'P3' AND dr.request_type = 'TRANSFER' " +
                                "AND dr.status = 'EN_ROUTE_PICKUP' " +
                                "AND da.id = (SELECT MAX(last_assignment.id) FROM dispatch_assignments last_assignment " +
                                "WHERE last_assignment.request_id = dr.id) ORDER BY u.id, dr.id",
                (resultSet, rowNumber) -> new ActiveTransferUnit(
                        resultSet.getInt("id"), resultSet.getString("call_sign"),
                        resultSet.getInt("current_junction_id"), resultSet.getString("unit_status"),
                        resultSet.getLong("active_request_id"),
                        Enums.PriorityTier.valueOf(resultSet.getString("priority_tier")),
                        Enums.RequestType.valueOf(resultSet.getString("request_type"))));
        List<UnitCandidate> candidates = new ArrayList<>();
        for (ActiveTransferUnit active : activeUnits) {
            if (excludedUnitIds.contains(active.unitId())
                    || !triageService.canPreempt(incomingRequest.priorityTier(), active.priorityTier(),
                    active.requestType(), Enums.UnitStatus.valueOf(active.unitStatus()))) {
                continue;
            }
            List<Integer> edges = jdbcTemplate.query(
                    "SELECT leg1_path_json, leg2_path_json FROM dispatch_assignments " +
                            "WHERE request_id = ? ORDER BY id DESC LIMIT 1",
                    resultSet -> {
                        if (!resultSet.next()) {
                            return List.of();
                        }
                        LinkedHashSet<Integer> activeEdges = new LinkedHashSet<>();
                        collectRouteEdges(resultSet.getString("leg1_path_json"), activeEdges);
                        collectRouteEdges(resultSet.getString("leg2_path_json"), activeEdges);
                        return List.copyOf(activeEdges);
                    },
                    active.activeRequestId());
            candidates.add(new UnitCandidate(active.unitId(), active.callSign(),
                    active.currentJunctionId(), active.activeRequestId(), edges));
        }
        return candidates;
    }

    private AttemptResult attemptCandidate(
            RequestRow request,
            Candidate candidate,
            Enums.EngineMode engineMode,
            String simRunId,
            double simClockMin) {
        return transactionTemplate.execute(status -> {
            List<Long> requestIds = new ArrayList<>();
            requestIds.add(request.id());
            if (candidate.preemptedRequestId() != null) {
                requestIds.add(candidate.preemptedRequestId());
            }
            requestIds = requestIds.stream().distinct().sorted().toList();
            List<LockedRequest> lockedRequests = lockRequests(requestIds);
            if (lockedRequests.size() != requestIds.size()) {
                status.setRollbackOnly();
                return null;
            }
            LockedRequest incoming = lockedRequests.stream()
                    .filter(row -> row.id() == request.id()).findFirst().orElse(null);
            if (incoming == null || !"QUEUED".equals(incoming.status())) {
                status.setRollbackOnly();
                return null;
            }
            if (candidate.preemptedRequestId() != null) {
                LockedRequest active = lockedRequests.stream()
                        .filter(row -> row.id() == candidate.preemptedRequestId()).findFirst().orElse(null);
                if (active == null || !"EN_ROUTE_PICKUP".equals(active.status())
                        || !triageService.canPreempt(request.priorityTier(), active.priorityTier(),
                        active.requestType(), Enums.UnitStatus.EN_ROUTE_PICKUP)) {
                    status.setRollbackOnly();
                    return null;
                }
            }

            String expectedUnitStatus = candidate.preemptedRequestId() == null
                    ? Enums.UnitStatus.IDLE.name() : Enums.UnitStatus.EN_ROUTE_PICKUP.name();
            List<Integer> unitRows = jdbcTemplate.query(
                    "SELECT id FROM fleet_units WHERE id = ? AND status = ? FOR UPDATE SKIP LOCKED",
                    (resultSet, rowNumber) -> resultSet.getInt("id"),
                    candidate.unitId(), expectedUnitStatus);
            if (unitRows.isEmpty()) {
                status.setRollbackOnly();
                return null;
            }

            List<HoldRow> preemptedHolds = candidate.preemptedRequestId() == null
                    ? List.of() : readHeldResources(candidate.preemptedRequestId());
            Set<Integer> capacityIds = new HashSet<>();
            Set<InventoryKey> inventoryKeys = new HashSet<>();
            if (candidate.resourceType().equals("ICU_BED") || candidate.resourceType().equals("GENERAL_BED")) {
                capacityIds.add(candidate.resourceFacilityId());
            } else {
                inventoryKeys.add(new InventoryKey(candidate.resourceFacilityId(), candidate.itemCode()));
            }
            if (candidate.extraInventoryFacilityId() != null && candidate.extraItemCode() != null) {
                inventoryKeys.add(new InventoryKey(
                        candidate.extraInventoryFacilityId(), candidate.extraItemCode()));
            }
            for (HoldRow hold : preemptedHolds) {
                if ("ICU_BED".equals(hold.resourceType()) || "GENERAL_BED".equals(hold.resourceType())) {
                    capacityIds.add(hold.facilityId());
                } else if (hold.itemCode() != null) {
                    inventoryKeys.add(new InventoryKey(hold.facilityId(), hold.itemCode()));
                }
            }
            if (!lockCapacityRows(capacityIds) || !lockInventoryRows(inventoryKeys)) {
                status.setRollbackOnly();
                return null;
            }

            boolean resourceReserved = reserveCandidateResource(candidate);
            if (!resourceReserved) {
                status.setRollbackOnly();
                return null;
            }
            if (!preemptedHolds.isEmpty()
                    && !releasePreemptedResources(candidate.preemptedRequestId(), preemptedHolds)) {
                status.setRollbackOnly();
                return null;
            }

            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            String requestStatus = Enums.UnitStatus.EN_ROUTE_PICKUP.name();
            jdbcTemplate.update(
                    "UPDATE fleet_units SET status = ? WHERE id = ?",
                    requestStatus, candidate.unitId());
            jdbcTemplate.update(
                    "UPDATE dispatch_requests SET status = ?, assigned_at = ?, " +
                            "dest_facility_id = COALESCE(?, dest_facility_id) WHERE id = ?",
                    requestStatus, now, candidate.targetFacilityId(), request.id());
            if (candidate.preemptedRequestId() != null) {
                jdbcTemplate.update(
                        "UPDATE dispatch_requests SET status = 'QUEUED', assigned_at = NULL, pickup_at = NULL " +
                                "WHERE id = ?",
                        candidate.preemptedRequestId());
                jdbcTemplate.update(
                        "UPDATE dispatch_assignments SET was_preempted = TRUE " +
                                "WHERE request_id = ? AND unit_id = ?",
                        candidate.preemptedRequestId(), candidate.unitId());
            }
            insertHold(request.id(), candidate.resourceFacilityId(), candidate.resourceType(),
                    candidate.itemCode(), REQUIRED_HOLD_QTY, now);
            if (candidate.extraInventoryFacilityId() != null && candidate.extraItemCode() != null) {
                insertHold(request.id(), candidate.extraInventoryFacilityId(), "INVENTORY",
                        candidate.extraItemCode(), REQUIRED_HOLD_QTY, now);
            }
            long assignmentId = insertAssignment(request.id(), candidate, engineMode);
            if (candidate.preemptedRequestId() != null) {
                logEvent(simRunId, simClockMin, "PREEMPTED", candidate.preemptedRequestId(),
                        candidate.unitId(), Map.of(
                                "incomingRequestId", request.id(),
                                "unitId", candidate.unitId(),
                                "requeuedRequestId", candidate.preemptedRequestId()));
            }
            return new AttemptResult(assignmentId, candidate.preemptedRequestId(),
                    requestStatus, candidate.preemptedRequestId() == null
                    ? "Dispatch assigned." : "Dispatch assigned after safe pre-pickup preemption.");
        });
    }

    private List<LockedRequest> lockRequests(List<Long> requestIds) {
        if (requestIds.isEmpty()) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT id, status, request_type, priority_tier FROM dispatch_requests WHERE id IN (" +
                        placeholders(requestIds.size()) + ") ORDER BY id FOR UPDATE",
                (resultSet, rowNumber) -> new LockedRequest(
                        resultSet.getLong("id"), resultSet.getString("status"),
                        Enums.RequestType.valueOf(resultSet.getString("request_type")),
                        Enums.PriorityTier.valueOf(resultSet.getString("priority_tier"))),
                requestIds.toArray());
    }

    private List<HoldRow> readHeldResources(long requestId) {
        return jdbcTemplate.query(
                "SELECT id, facility_id, resource_type, item_code, qty FROM resource_holds " +
                        "WHERE request_id = ? AND hold_status = 'HELD' ORDER BY id",
                (resultSet, rowNumber) -> new HoldRow(
                        resultSet.getLong("id"),
                        resultSet.getInt("facility_id"),
                        resultSet.getString("resource_type"),
                        resultSet.getString("item_code"),
                        resultSet.getInt("qty")),
                requestId);
    }

    private boolean lockCapacityRows(Set<Integer> facilityIds) {
        if (facilityIds.isEmpty()) {
            return true;
        }
        List<Integer> ordered = facilityIds.stream().sorted().toList();
        List<Integer> locked = jdbcTemplate.query(
                "SELECT facility_id FROM hospital_capacity WHERE facility_id IN (" +
                        placeholders(ordered.size()) + ") ORDER BY facility_id FOR UPDATE",
                (resultSet, rowNumber) -> resultSet.getInt("facility_id"),
                ordered.toArray());
        return new HashSet<>(locked).containsAll(ordered);
    }

    private boolean lockInventoryRows(Set<InventoryKey> keys) {
        if (keys.isEmpty()) {
            return true;
        }
        List<InventoryKey> ordered = keys.stream()
                .sorted(Comparator.comparingInt(InventoryKey::facilityId).thenComparing(InventoryKey::itemCode))
                .toList();
        String predicate = ordered.stream().map(ignored -> "(facility_id = ? AND item_code = ?)")
                .collect(java.util.stream.Collectors.joining(" OR "));
        List<Object> args = new ArrayList<>();
        for (InventoryKey key : ordered) {
            args.add(key.facilityId());
            args.add(key.itemCode());
        }
        List<InventoryKey> locked = jdbcTemplate.query(
                "SELECT facility_id, item_code FROM supply_inventory WHERE " + predicate +
                        " ORDER BY facility_id, item_code FOR UPDATE",
                (resultSet, rowNumber) -> new InventoryKey(
                        resultSet.getInt("facility_id"), resultSet.getString("item_code")),
                args.toArray());
        return new HashSet<>(locked).containsAll(ordered);
    }

    private boolean reserveCandidateResource(Candidate candidate) {
        boolean primaryReserved;
        if ("ICU_BED".equals(candidate.resourceType()) || "GENERAL_BED".equals(candidate.resourceType())) {
            String column = "ICU_BED".equals(candidate.resourceType()) ? "icu_beds" : "general_beds";
            primaryReserved = jdbcTemplate.update(
                    "UPDATE hospital_capacity SET " + column + " = " + column +
                            " - 1 WHERE facility_id = ? AND " + column + " > 0",
                    candidate.resourceFacilityId()) == 1;
        } else {
            primaryReserved = jdbcTemplate.update(
                    "UPDATE supply_inventory SET qty_available = qty_available - ? " +
                            "WHERE facility_id = ? AND item_code = ? AND qty_available >= ?",
                    REQUIRED_HOLD_QTY, candidate.resourceFacilityId(), candidate.itemCode(),
                    REQUIRED_HOLD_QTY) == 1;
        }
        if (!primaryReserved) {
            return false;
        }
        return candidate.extraInventoryFacilityId() == null
                || jdbcTemplate.update(
                "UPDATE supply_inventory SET qty_available = qty_available - ? " +
                        "WHERE facility_id = ? AND item_code = ? AND qty_available >= ?",
                REQUIRED_HOLD_QTY, candidate.extraInventoryFacilityId(), candidate.extraItemCode(),
                REQUIRED_HOLD_QTY) == 1;
    }

    private boolean releasePreemptedResources(long requestId, List<HoldRow> observedHolds) {
        List<HoldRow> holds = jdbcTemplate.query(
                "SELECT id, facility_id, resource_type, item_code, qty FROM resource_holds " +
                        "WHERE request_id = ? AND hold_status = 'HELD' ORDER BY id FOR UPDATE",
                (resultSet, rowNumber) -> new HoldRow(
                        resultSet.getLong("id"),
                        resultSet.getInt("facility_id"),
                        resultSet.getString("resource_type"),
                        resultSet.getString("item_code"),
                        resultSet.getInt("qty")),
                requestId);
        if (holds.size() != observedHolds.size()) {
            return false;
        }
        for (HoldRow hold : holds) {
            int changed = jdbcTemplate.update(
                    "UPDATE resource_holds SET hold_status = 'RELEASED' " +
                            "WHERE id = ? AND hold_status = 'HELD'",
                    hold.id());
            if (changed != 1) {
                return false;
            }
            restoreResource(hold);
        }
        return true;
    }

    private void restoreResource(HoldRow hold) {
        if ("ICU_BED".equals(hold.resourceType()) || "GENERAL_BED".equals(hold.resourceType())) {
            String column = "ICU_BED".equals(hold.resourceType()) ? "icu_beds" : "general_beds";
            int restored = jdbcTemplate.update(
                    "UPDATE hospital_capacity SET " + column + " = " + column +
                            " + ? WHERE facility_id = ?",
                    hold.qty(), hold.facilityId());
            if (restored != 1) {
                throw new IllegalStateException("Could not restore a held hospital bed");
            }
        } else if ("INVENTORY".equals(hold.resourceType()) && hold.itemCode() != null) {
            int restored = jdbcTemplate.update(
                    "UPDATE supply_inventory SET qty_available = qty_available + ? " +
                            "WHERE facility_id = ? AND item_code = ?",
                    hold.qty(), hold.facilityId(), hold.itemCode());
            if (restored != 1) {
                throw new IllegalStateException("Could not restore held supply inventory");
            }
        }
    }

    private void insertHold(long requestId, int facilityId, String resourceType,
                            String itemCode, int qty, Timestamp now) {
        jdbcTemplate.update(
                "INSERT INTO resource_holds " +
                        "(request_id, facility_id, resource_type, item_code, qty, hold_status, expires_at) " +
                        "VALUES (?, ?, ?, ?, ?, 'HELD', ?)",
                requestId, facilityId, resourceType, itemCode, qty,
                Timestamp.valueOf(now.toLocalDateTime().plusMinutes(HOLD_TTL_MINS)));
    }

    private long insertAssignment(long requestId, Candidate candidate, Enums.EngineMode engineMode) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO dispatch_assignments " +
                            "(request_id, unit_id, source_facility_id, target_facility_id, " +
                            "leg1_path_json, leg2_path_json, planned_eta_mins, actual_mins, " +
                            "cost_breakdown_json, was_preempted, engine_mode) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, requestId);
            statement.setInt(2, candidate.unitId());
            statement.setObject(3, candidate.sourceFacilityId());
            statement.setObject(4, candidate.targetFacilityId());
            statement.setString(5, objectMapper.writeValueAsString(candidate.leg1()));
            statement.setString(6, objectMapper.writeValueAsString(candidate.leg2()));
            statement.setDouble(7, candidate.totalScoreMins());
            statement.setString(8, objectMapper.writeValueAsString(candidate.scorecard()));
            statement.setBoolean(9, candidate.preemptedRequestId() != null);
            statement.setString(10, engineMode.name());
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Assignment insert did not return a generated id");
        }
        return key.longValue();
    }

    private Long insertRequest(CreateRequestCommand command, Long parentRequestId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO dispatch_requests " +
                            "(idempotency_key, request_type, priority_tier, origin_junction_id, " +
                            "dest_facility_id, req_amb_type, req_bed_type, req_item_code, " +
                            "cold_chain_required, parent_request_id, status, created_at) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'QUEUED', ?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, command.idempotencyKey());
            statement.setString(2, command.requestType().name());
            statement.setString(3, command.priorityTier().name());
            statement.setInt(4, command.originJunctionId());
            statement.setObject(5, command.destFacilityId());
            statement.setString(6, command.reqAmbType());
            statement.setString(7, command.reqBedType());
            statement.setString(8, command.reqItemCode());
            statement.setBoolean(9, command.coldChainRequired());
            statement.setObject(10, parentRequestId);
            statement.setTimestamp(11, Timestamp.valueOf(LocalDateTime.now()));
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? null : key.longValue();
    }

    public int releaseHoldsForRequest(long requestId) {
        Integer released = transactionTemplate.execute(status -> {
            if (lockRequests(List.of(requestId)).isEmpty()) {
                return 0;
            }
            List<HoldRow> observed = readHeldResources(requestId);
            return releaseLockedHolds(requestId, observed, null, false);
        });
        return released == null ? 0 : released;
    }

    public int consumeHoldsForRequest(long requestId) {
        Integer consumed = transactionTemplate.execute(status -> {
            if (lockRequests(List.of(requestId)).isEmpty()) {
                return 0;
            }
            List<Long> holdIds = jdbcTemplate.query(
                    "SELECT id FROM resource_holds WHERE request_id = ? AND hold_status = 'HELD' " +
                            "ORDER BY id FOR UPDATE",
                    (resultSet, rowNumber) -> resultSet.getLong("id"),
                    requestId);
            int changed = 0;
            for (Long holdId : holdIds) {
                changed += jdbcTemplate.update(
                        "UPDATE resource_holds SET hold_status = 'CONSUMED' " +
                                "WHERE id = ? AND hold_status = 'HELD'",
                        holdId);
            }
            return changed;
        });
        return consumed == null ? 0 : consumed;
    }

    public int expireStaleHolds(Instant now) {
        Objects.requireNonNull(now, "now");
        List<Long> requestIds = jdbcTemplate.query(
                "SELECT DISTINCT request_id FROM resource_holds " +
                        "WHERE hold_status = 'HELD' AND expires_at <= ? ORDER BY request_id",
                (resultSet, rowNumber) -> resultSet.getLong("request_id"),
                Timestamp.from(now));
        int expired = 0;
        for (Long requestId : requestIds) {
            Integer count = transactionTemplate.execute(status -> {
                if (lockRequests(List.of(requestId)).isEmpty()) {
                    return 0;
                }
                List<HoldRow> observed = readHeldResourcesBefore(requestId, Timestamp.from(now));
                return releaseLockedHolds(requestId, observed, Timestamp.from(now), true);
            });
            if (count != null) {
                expired += count;
            }
        }
        return expired;
    }

    private List<HoldRow> readHeldResourcesBefore(long requestId, Timestamp now) {
        return jdbcTemplate.query(
                "SELECT id, facility_id, resource_type, item_code, qty FROM resource_holds " +
                        "WHERE request_id = ? AND hold_status = 'HELD' AND expires_at <= ? ORDER BY id",
                (resultSet, rowNumber) -> new HoldRow(
                        resultSet.getLong("id"),
                        resultSet.getInt("facility_id"),
                        resultSet.getString("resource_type"),
                        resultSet.getString("item_code"),
                        resultSet.getInt("qty")),
                requestId, now);
    }

    private int releaseLockedHolds(
            long requestId, List<HoldRow> observed, Timestamp expiryCutoff, boolean expire) {
        if (observed.isEmpty()) {
            return 0;
        }
        Set<Integer> capacityIds = new HashSet<>();
        Set<InventoryKey> inventoryKeys = new HashSet<>();
        for (HoldRow hold : observed) {
            if ("ICU_BED".equals(hold.resourceType()) || "GENERAL_BED".equals(hold.resourceType())) {
                capacityIds.add(hold.facilityId());
            } else if ("INVENTORY".equals(hold.resourceType()) && hold.itemCode() != null) {
                inventoryKeys.add(new InventoryKey(hold.facilityId(), hold.itemCode()));
            }
        }
        if (!lockCapacityRows(capacityIds) || !lockInventoryRows(inventoryKeys)) {
            throw new IllegalStateException("A held resource no longer exists in its capacity or inventory table");
        }
        String expiryPredicate = expire ? " AND expires_at <= ?" : "";
        List<Object> args = new ArrayList<>();
        args.add(requestId);
        if (expire) {
            args.add(expiryCutoff);
        }
        List<HoldRow> locked = jdbcTemplate.query(
                "SELECT id, facility_id, resource_type, item_code, qty FROM resource_holds " +
                        "WHERE request_id = ? AND hold_status = 'HELD'" + expiryPredicate +
                        " ORDER BY id FOR UPDATE",
                (resultSet, rowNumber) -> new HoldRow(
                        resultSet.getLong("id"),
                        resultSet.getInt("facility_id"),
                        resultSet.getString("resource_type"),
                        resultSet.getString("item_code"),
                        resultSet.getInt("qty")),
                args.toArray());
        int released = 0;
        String nextStatus = expire ? "EXPIRED" : "RELEASED";
        for (HoldRow hold : locked) {
            if (jdbcTemplate.update(
                    "UPDATE resource_holds SET hold_status = ? " +
                            "WHERE id = ? AND hold_status = 'HELD'",
                    nextStatus, hold.id()) == 1) {
                restoreResource(hold);
                released++;
            }
        }
        return released;
    }

    public void logEvent(
            String simRunId,
            double simClockMin,
            String eventType,
            Long requestId,
            Integer unitId,
            Map<String, Object> payloadMap) {
        if (!Double.isFinite(simClockMin) || simClockMin < 0.0) {
            throw new IllegalArgumentException("Simulation clock must be finite and non-negative");
        }
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(payloadMap, "payloadMap");
        jdbcTemplate.update(
                "INSERT INTO simulation_events " +
                        "(sim_run_id, sim_clock_min, event_type, request_id, unit_id, payload_json, created_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?)",
                simRunId == null || simRunId.isBlank() ? "live" : simRunId,
                simClockMin, eventType, requestId, unitId,
                objectMapper.writeValueAsString(payloadMap), Timestamp.from(Instant.now()));
    }

    private Long maybeCreateLinkedBloodRequest(
            CreateRequestCommand command, DispatchOutcome outcome, long parentRequestId) {
        if (command.requestType() != Enums.RequestType.EMERGENCY
                || command.reqItemCode() == null
                || !command.reqItemCode().startsWith("BLOOD_")
                || outcome.targetFacilityId() == null) {
            return null;
        }
        String itemCode = inventoryItemCode(command.reqItemCode());
        Integer heldBlood = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM resource_holds WHERE request_id = ? AND facility_id = ? " +
                        "AND resource_type = 'INVENTORY' AND item_code = ? " +
                        "AND hold_status IN ('HELD', 'CONSUMED')",
                Integer.class, parentRequestId, outcome.targetFacilityId(), itemCode);
        if (heldBlood != null && heldBlood > 0) {
            return null;
        }
        Integer destinationStock = jdbcTemplate.query(
                "SELECT qty_available FROM supply_inventory WHERE facility_id = ? AND item_code = ?",
                resultSet -> resultSet.next() ? resultSet.getInt("qty_available") : null,
                outcome.targetFacilityId(), itemCode);
        if (destinationStock != null && destinationStock > 0) {
            return null;
        }
        List<SupplySource> stockedFacilities = jdbcTemplate.query(
                "SELECT f.id, f.name, f.junction_id, h.avg_prep_mins, h.has_cold_chain, i.qty_available " +
                        "FROM facilities f JOIN supply_hubs h ON h.facility_id = f.id " +
                        "JOIN supply_inventory i ON i.facility_id = f.id " +
                        "WHERE f.facility_type IN ('HOSPITAL', 'BLOOD_BANK') " +
                        "AND i.item_code = ? AND i.qty_available > 0 AND h.has_cold_chain = TRUE " +
                        "ORDER BY f.id",
                (resultSet, rowNumber) -> new SupplySource(
                        resultSet.getInt("id"), resultSet.getString("name"),
                        resultSet.getInt("junction_id"), resultSet.getDouble("avg_prep_mins"),
                        resultSet.getBoolean("has_cold_chain"), resultSet.getInt("qty_available")),
                itemCode);
        Destination target = loadDestination(outcome.targetFacilityId());
        if (target == null) {
            return null;
        }
        SupplySource source = stockedFacilities.stream()
                .filter(facility -> graphRouterService.findRoute(
                        facility.junctionId(), target.junctionId(), command.engineMode()).reachable())
                .min(Comparator.comparingDouble(facility -> graphRouterService.findRoute(
                        facility.junctionId(), target.junctionId(), command.engineMode()).etaMins()))
                .orElse(null);
        if (source == null) {
            return null;
        }

        String idempotencyKey = parentRequestId + "-BLOOD";
        Long existingId = findRequestId(idempotencyKey);
        if (existingId != null) {
            return existingId;
        }
        CreateRequestCommand bloodCommand = new CreateRequestCommand(
                idempotencyKey,
                Enums.RequestType.BLOOD_STAT,
                Enums.PriorityTier.P2,
                source.junctionId(),
                target.facilityId(),
                null,
                null,
                command.reqItemCode(),
                true,
                command.engineMode(),
                command.simRunId(),
                command.simClockMin());
        Long bloodRequestId;
        try {
            bloodRequestId = transactionTemplate.execute(status -> insertRequest(bloodCommand, parentRequestId));
        } catch (DuplicateKeyException duplicateKeyException) {
            bloodRequestId = findRequestId(idempotencyKey);
            if (bloodRequestId == null) {
                throw duplicateKeyException;
            }
        }
        if (bloodRequestId == null) {
            throw new IllegalStateException("Linked blood request insert did not return an id");
        }
        DispatchOutcome bloodOutcome = dispatchQueuedRequest(
                bloodRequestId, Set.of(), command.engineMode(), command.simRunId(), command.simClockMin());
        logEvent(command.simRunId(), command.simClockMin(), "BLOOD_LINKED",
                parentRequestId, outcome.unitId(), Map.of(
                        "linkedRequestId", bloodRequestId,
                        "targetFacilityId", target.facilityId(),
                        "sourceFacilityId", source.facilityId(),
                        "assigned", bloodOutcome.assigned()));
        return bloodRequestId;
    }

    private int inventoryQuantity(int facilityId, String itemCode) {
        Integer quantity = jdbcTemplate.query(
                "SELECT qty_available FROM supply_inventory WHERE facility_id = ? AND item_code = ?",
                resultSet -> resultSet.next() ? resultSet.getInt("qty_available") : null,
                facilityId, itemCode);
        return quantity == null ? 0 : quantity;
    }

    private static ExplainableScorecard withLinkedBloodRequest(
            ExplainableScorecard scorecard, Long linkedBloodRequestId) {
        if (scorecard == null) {
            return null;
        }
        return new ExplainableScorecard(scorecard.unitId(), scorecard.unitCallSign(),
                scorecard.sourceFacilityId(), scorecard.targetFacilityId(), scorecard.targetFacilityName(),
                scorecard.leg1Mins(), scorecard.leg2Mins(), scorecard.prepWaitMins(),
                scorecard.herdPenaltyMins(), scorecard.stalenessPenaltyMins(),
                scorecard.totalScoreMins(), linkedBloodRequestId, scorecard.disqualified());
    }

    private RequestRow loadRequest(long requestId) {
        return jdbcTemplate.query(
                "SELECT id, request_type, priority_tier, origin_junction_id, dest_facility_id, " +
                        "req_amb_type, req_bed_type, req_item_code, cold_chain_required, status, created_at " +
                        "FROM dispatch_requests WHERE id = ?",
                resultSet -> resultSet.next() ? mapRequest(resultSet) : null,
                requestId);
    }

    private RequestRow mapRequest(ResultSet resultSet) throws SQLException {
        Number destination = (Number) resultSet.getObject("dest_facility_id");
        Timestamp createdAt = resultSet.getTimestamp("created_at");
        return new RequestRow(
                resultSet.getLong("id"),
                Enums.RequestType.valueOf(resultSet.getString("request_type")),
                Enums.PriorityTier.valueOf(resultSet.getString("priority_tier")),
                resultSet.getInt("origin_junction_id"),
                destination == null ? null : destination.intValue(),
                resultSet.getString("req_amb_type"),
                resultSet.getString("req_bed_type"),
                resultSet.getString("req_item_code"),
                resultSet.getBoolean("cold_chain_required"),
                resultSet.getString("status"),
                createdAt == null ? null : createdAt.toLocalDateTime());
    }

    private DispatchOutcome findExistingOutcome(String idempotencyKey, boolean duplicate) {
        return jdbcTemplate.query(
                "SELECT dr.id AS request_id, dr.status, da.id AS assignment_id, da.unit_id, " +
                        "da.target_facility_id, da.leg1_path_json, da.leg2_path_json, da.cost_breakdown_json, " +
                        "(SELECT linked.id FROM dispatch_requests linked WHERE linked.parent_request_id = dr.id " +
                        "AND linked.request_type = 'BLOOD_STAT' ORDER BY linked.id LIMIT 1) AS linked_blood_request_id, " +
                        "da.was_preempted FROM dispatch_requests dr LEFT JOIN dispatch_assignments da " +
                        "ON da.id = (SELECT MAX(last_assignment.id) FROM dispatch_assignments last_assignment " +
                        "WHERE last_assignment.request_id = dr.id) WHERE dr.idempotency_key = ?",
                resultSet -> {
                    if (!resultSet.next()) {
                        return null;
                    }
                    long requestId = resultSet.getLong("request_id");
                    long assignmentIdValue = resultSet.getLong("assignment_id");
                    Long assignmentId = resultSet.wasNull() ? null : assignmentIdValue;
                    int unitIdValue = resultSet.getInt("unit_id");
                    Integer unitId = resultSet.wasNull() ? null : unitIdValue;
                    int targetValue = resultSet.getInt("target_facility_id");
                    Integer targetFacilityId = resultSet.wasNull() ? null : targetValue;
                    long linkedValue = resultSet.getLong("linked_blood_request_id");
                    Long linkedBloodRequestId = resultSet.wasNull() ? null : linkedValue;
                    String firstLegJson = resultSet.getString("leg1_path_json");
                    String secondLegJson = resultSet.getString("leg2_path_json");
                    String scoreJson = resultSet.getString("cost_breakdown_json");
                    return new DispatchOutcome(requestId, assignmentId, duplicate,
                            assignmentId != null, null, linkedBloodRequestId, resultSet.getString("status"),
                            unitId, targetFacilityId, readRoute(firstLegJson), readRoute(secondLegJson),
                            readScorecard(scoreJson), duplicate
                            ? "Idempotency key already exists; returning the original request."
                            : "Existing request loaded.");
                },
                idempotencyKey);
    }

    private Long findRequestId(String idempotencyKey) {
        return jdbcTemplate.query(
                "SELECT id FROM dispatch_requests WHERE idempotency_key = ?",
                resultSet -> resultSet.next() ? resultSet.getLong("id") : null,
                idempotencyKey);
    }

    private RouteResult readRoute(String json) {
        return json == null ? null : objectMapper.readValue(json, RouteResult.class);
    }

    private ExplainableScorecard readScorecard(String json) {
        return json == null ? null : objectMapper.readValue(json, ExplainableScorecard.class);
    }

    private Destination loadDestination(int facilityId) {
        return jdbcTemplate.query(
                "SELECT id, name, junction_id FROM facilities WHERE id = ?",
                resultSet -> resultSet.next()
                        ? new Destination(resultSet.getInt("id"),
                        resultSet.getString("name"), resultSet.getInt("junction_id")) : null,
                facilityId);
    }

    private HospitalCandidate mapHospital(ResultSet resultSet) throws SQLException {
        Timestamp lastReportedAt = resultSet.getTimestamp("last_reported_at");
        return new HospitalCandidate(
                resultSet.getInt("id"),
                resultSet.getString("name"),
                resultSet.getInt("junction_id"),
                resultSet.getInt("trauma_level"),
                resultSet.getInt("icu_beds"),
                resultSet.getInt("general_beds"),
                lastReportedAt == null ? null : lastReportedAt.toLocalDateTime());
    }

    private double routeHerdPenalty(RouteResult route) {
        return route.edgeIds().stream()
                .mapToDouble(edgeId -> GraphRouterService.HERD_ALPHA
                        * graphRouterService.getActiveUnitsOnEdge(edgeId))
                .sum();
    }

    private static boolean isStale(LocalDateTime lastReportedAt) {
        return lastReportedAt == null || lastReportedAt.isBefore(LocalDateTime.now().minusMinutes(15));
    }

    private static boolean isReportedMoreThan15MinutesOld(LocalDateTime lastReportedAt) {
        return lastReportedAt != null
                && lastReportedAt.isBefore(LocalDateTime.now().minusMinutes(15));
    }

    private static String bedColumn(String bedType) {
        if (bedType == null || bedType.isBlank()
                || "GENERAL".equalsIgnoreCase(bedType)
                || "GENERAL_BED".equalsIgnoreCase(bedType)) {
            return "general_beds";
        }
        if ("ICU".equalsIgnoreCase(bedType) || "ICU_BED".equalsIgnoreCase(bedType)) {
            return "icu_beds";
        }
        throw new IllegalArgumentException("Unsupported bed type: " + bedType);
    }

    private static int requiredTraumaLevel(Enums.PriorityTier tier) {
        return switch (tier) {
            case P1 -> 3;
            case P2 -> 2;
            case P3, P4 -> 1;
        };
    }

    private static Enums.UnitClass requestedAmbulanceClass(RequestRow request) {
        String requested = request.reqAmbType();
        if (requested == null || requested.isBlank()) {
            return request.requestType() == Enums.RequestType.EMERGENCY
                    ? Enums.UnitClass.ALS_AMB : Enums.UnitClass.BLS_AMB;
        }
        Enums.UnitClass unitClass;
        try {
            unitClass = Enums.UnitClass.valueOf(requested);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Unsupported ambulance type: " + requested, exception);
        }
        if (unitClass == Enums.UnitClass.MED_COURIER) {
            throw new IllegalArgumentException("Emergency and transfer requests require an ambulance");
        }
        return unitClass;
    }

    private static String inventoryItemCode(String requestedItemCode) {
        return requestedItemCode.startsWith("BLOOD_")
                ? requestedItemCode.substring("BLOOD_".length())
                : requestedItemCode;
    }

    private static List<Integer> concatEdges(RouteResult first, RouteResult second) {
        LinkedHashSet<Integer> edgeIds = new LinkedHashSet<>();
        if (first != null) {
            edgeIds.addAll(first.edgeIds());
        }
        if (second != null) {
            edgeIds.addAll(second.edgeIds());
        }
        return List.copyOf(edgeIds);
    }

    private void collectRouteEdges(String routeJson, Set<Integer> destination) {
        RouteResult route = readRoute(routeJson);
        if (route != null) {
            destination.addAll(route.edgeIds());
        }
    }

    private static void validateCommand(CreateRequestCommand command) {
        Objects.requireNonNull(command, "command");
        if (command.idempotencyKey() == null || command.idempotencyKey().isBlank()
                || command.idempotencyKey().length() > 80) {
            throw new IllegalArgumentException("Idempotency key must contain 1 to 80 characters");
        }
        Objects.requireNonNull(command.requestType(), "requestType");
        Objects.requireNonNull(command.priorityTier(), "priorityTier");
        Objects.requireNonNull(command.engineMode(), "engineMode");
        if (command.originJunctionId() <= 0 || !Double.isFinite(command.simClockMin())
                || command.simClockMin() < 0.0) {
            throw new IllegalArgumentException("Origin junction and simulation clock are invalid");
        }
    }

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    public List<RerouteAlert> handleRoadUpdate(
            int roadId, boolean isBlocked, double trafficMultiplier,
            String simRunId, double simClockMin) {
        if (!Double.isFinite(trafficMultiplier) || trafficMultiplier < 1.0) {
            throw new IllegalArgumentException("Traffic multiplier must be finite and at least 1.0");
        }
        GraphRouterService.EdgeSnapshot oldEdge =
                graphRouterService.getCurrentGraphSnapshot().edgesById().get(roadId);
        if (oldEdge == null) {
            throw new IllegalArgumentException("Unknown road id: " + roadId);
        }
        transactionTemplate.executeWithoutResult(status -> {
            int updated = jdbcTemplate.update(
                    "UPDATE roads SET is_blocked = ?, traffic_multiplier = ? WHERE id = ?",
                    isBlocked, trafficMultiplier, roadId);
            if (updated != 1) {
                throw new IllegalStateException("Road update did not affect exactly one row");
            }
        });
        graphRouterService.updateEdgeState(roadId, isBlocked, trafficMultiplier);

        List<ActiveAssignment> assignments = loadActiveAssignments();
        List<RerouteAlert> alerts = new ArrayList<>();
        for (ActiveAssignment assignment : assignments) {
            boolean rerouteLeg1 = assignment.leg1() != null
                    && graphRouterService.isEdgeInPath(assignment.leg1().edgeIds(), roadId);
            boolean rerouteLeg2 = assignment.leg2() != null
                    && graphRouterService.isEdgeInPath(assignment.leg2().edgeIds(), roadId);
            if (!rerouteLeg1 && !rerouteLeg2) {
                continue;
            }
            RouteResult replacementLeg1 = rerouteLeg1
                    ? routeBetween(assignment.leg1(), Enums.EngineMode.DIJKSTRA) : assignment.leg1();
            RouteResult replacementLeg2 = rerouteLeg2
                    ? routeBetween(assignment.leg2(), Enums.EngineMode.DIJKSTRA) : assignment.leg2();
            if (replacementLeg1 == null || !replacementLeg1.reachable()
                    || (replacementLeg2 != null && !replacementLeg2.reachable())) {
                continue;
            }
            double oldEta = routeEta(assignment.leg1()) + routeEta(assignment.leg2());
            double newEta = routeEta(replacementLeg1) + routeEta(replacementLeg2);
            double plannedEta = Math.max(0.0, assignment.plannedEtaMins() - oldEta + newEta);
            String leg1Json = objectMapper.writeValueAsString(replacementLeg1);
            String leg2Json = replacementLeg2 == null ? null : objectMapper.writeValueAsString(replacementLeg2);
            transactionTemplate.executeWithoutResult(status -> {
                jdbcTemplate.update(
                        "UPDATE dispatch_assignments SET leg1_path_json = ?, leg2_path_json = ?, " +
                                "planned_eta_mins = ?, reroute_count = reroute_count + 1 WHERE id = ?",
                        leg1Json, leg2Json, plannedEta, assignment.assignmentId());
                logEvent(simRunId, simClockMin, "REROUTED", assignment.requestId(), assignment.unitId(),
                        Map.of("blockedRoadId", roadId, "oldEtaMins", oldEta, "newEtaMins", newEta));
            });
            List<Integer> oldEdges = concatEdges(assignment.leg1(), assignment.leg2());
            List<Integer> newEdges = concatEdges(replacementLeg1, replacementLeg2);
            graphRouterService.releaseActiveEdges(oldEdges);
            graphRouterService.registerActiveEdges(newEdges);
            RouteResult affectedOld = rerouteLeg1 ? assignment.leg1() : assignment.leg2();
            RouteResult affectedNew = rerouteLeg1 ? replacementLeg1 : replacementLeg2;
            TurnInstruction nextTurn = affectedNew.turns().isEmpty() ? null : affectedNew.turns().get(0);
            String nextAction = nextTurn == null ? "Continue to the destination"
                    : nextTurn.instructionText();
            alerts.add(new RerouteAlert(assignment.requestId(), assignment.assignmentId(),
                    assignment.unitId(), assignment.unitCallSign(), roadId, oldEdge.name(),
                    oldEta, newEta, affectedOld.polyline(), affectedNew.polyline(), nextTurn,
                    false, null, "Route updated: " + nextAction + "."));
        }
        return List.copyOf(alerts);
    }

    public List<RerouteAlert> handleHospitalCapacityChange(
            int facilityId,
            Integer icuBeds,
            Integer generalBeds,
            boolean markStale,
            String simRunId,
            double simClockMin) {
        List<ActiveAssignment> assignmentsBeforeUpdate = loadAssignmentsForTarget(facilityId);
        List<Long> requestIds = assignmentsBeforeUpdate.stream()
                .map(ActiveAssignment::requestId).distinct().sorted().toList();
        List<Integer> unitIds = assignmentsBeforeUpdate.stream()
                .map(ActiveAssignment::unitId).distinct().sorted().toList();
        transactionTemplate.executeWithoutResult(status -> {
            if (!requestIds.isEmpty() && lockRequests(requestIds).size() != requestIds.size()) {
                status.setRollbackOnly();
                throw new IllegalStateException("Could not lock active requests before capacity update");
            }
            if (!lockUnitRows(unitIds)) {
                status.setRollbackOnly();
                throw new IllegalStateException("Could not lock active units before capacity update");
            }
            int updated = jdbcTemplate.update(
                    "UPDATE hospital_capacity SET icu_beds = COALESCE(?, icu_beds), " +
                            "general_beds = COALESCE(?, general_beds) WHERE facility_id = ?",
                    icuBeds, generalBeds, facilityId);
            if (updated != 1) {
                throw new IllegalArgumentException("Unknown hospital capacity facility id: " + facilityId);
            }
            String reportedAtUpdate = markStale
                    ? "UPDATE facilities SET last_reported_at = DATE_SUB(NOW(), INTERVAL 16 MINUTE) " +
                    "WHERE id = ?"
                    : "UPDATE facilities SET last_reported_at = NOW() WHERE id = ?";
            jdbcTemplate.update(reportedAtUpdate, facilityId);
        });

        boolean noIcuBeds = icuBeds != null && icuBeds == 0;
        boolean noGeneralBeds = generalBeds != null && generalBeds == 0;
        if (!noIcuBeds && !noGeneralBeds) {
            return List.of();
        }
        List<ActiveAssignment> affected = assignmentsBeforeUpdate;
        List<RerouteAlert> alerts = new ArrayList<>();
        for (ActiveAssignment assignment : affected) {
            RequestRow request = loadRequest(assignment.requestId());
            if (request == null) {
                continue;
            }
            String bedResource = bedColumn(request.reqBedType()).equals("icu_beds")
                    ? "ICU_BED" : "GENERAL_BED";
            if (("ICU_BED".equals(bedResource) && !noIcuBeds)
                    || ("GENERAL_BED".equals(bedResource) && !noGeneralBeds)) {
                continue;
            }
            HospitalCandidate alternative = findAlternativeHospital(request, facilityId, bedResource,
                    assignment.leg2() == null ? Enums.EngineMode.DIJKSTRA : assignment.leg2().engineMode());
            if (alternative == null) {
                continue;
            }
            RouteResult newLeg2 = graphRouterService.findRoute(
                    request.originJunctionId(), alternative.junctionId(),
                    assignment.leg2() == null ? Enums.EngineMode.DIJKSTRA : assignment.leg2().engineMode());
            if (!newLeg2.reachable()) {
                continue;
            }
            if (redirectAssignment(assignment, request, facilityId, alternative, bedResource,
                    newLeg2, simRunId, simClockMin)) {
                List<Integer> oldEdges = concatEdges(assignment.leg1(), assignment.leg2());
                List<Integer> newEdges = concatEdges(assignment.leg1(), newLeg2);
                graphRouterService.releaseActiveEdges(oldEdges);
                graphRouterService.registerActiveEdges(newEdges);
                TurnInstruction nextTurn = newLeg2.turns().isEmpty() ? null : newLeg2.turns().get(0);
                alerts.add(new RerouteAlert(assignment.requestId(), assignment.assignmentId(),
                        assignment.unitId(), assignment.unitCallSign(), -1,
                        "Hospital capacity change", routeEta(assignment.leg2()), newLeg2.etaMins(),
                        assignment.leg2() == null ? List.of() : assignment.leg2().polyline(),
                        newLeg2.polyline(), nextTurn, true, alternative.facilityId(),
                        "Hospital capacity changed. Redirecting to " + alternative.name() + "."));
            }
        }
        return List.copyOf(alerts);
    }

    private HospitalCandidate findAlternativeHospital(
            RequestRow request, int excludedFacilityId, String bedResource, Enums.EngineMode engineMode) {
        String bedColumn = "ICU_BED".equals(bedResource) ? "icu_beds" : "general_beds";
        int traumaLevel = requiredTraumaLevel(request.priorityTier());
        List<HospitalCandidate> alternatives = jdbcTemplate.query(
                "SELECT f.id, f.name, f.junction_id, f.last_reported_at, hc.trauma_level, " +
                        "hc.icu_beds, hc.general_beds FROM facilities f " +
                        "JOIN hospital_capacity hc ON hc.facility_id = f.id " +
                        "WHERE f.facility_type = 'HOSPITAL' AND f.id <> ? AND hc." + bedColumn +
                        " > 0 AND hc.trauma_level >= ? ORDER BY f.id",
                (resultSet, rowNumber) -> mapHospital(resultSet),
                excludedFacilityId, traumaLevel);
        return alternatives.stream()
                .filter(hospital -> graphRouterService.findRoute(request.originJunctionId(),
                        hospital.junctionId(), engineMode).reachable())
                .min(Comparator.comparingDouble(hospital -> graphRouterService.findRoute(
                                request.originJunctionId(), hospital.junctionId(), engineMode).etaMins()
                        + (isReportedMoreThan15MinutesOld(hospital.lastReportedAt())
                        ? STALE_HOSPITAL_PENALTY_MINS : 0.0)))
                .orElse(null);
    }

    private boolean redirectAssignment(
            ActiveAssignment assignment,
            RequestRow request,
            int oldFacilityId,
            HospitalCandidate newFacility,
            String bedResource,
            RouteResult newLeg2,
            String simRunId,
            double simClockMin) {
        Boolean redirected = transactionTemplate.execute(status -> {
            List<LockedRequest> requestRows = lockRequests(List.of(request.id()));
            if (requestRows.isEmpty()
                    || !List.of("EN_ROUTE_PICKUP", "EN_ROUTE_DEST").contains(requestRows.get(0).status())) {
                status.setRollbackOnly();
                return false;
            }
            List<Integer> lockedUnit = jdbcTemplate.query(
                    "SELECT id FROM fleet_units WHERE id = ? FOR UPDATE SKIP LOCKED",
                    (resultSet, rowNumber) -> resultSet.getInt("id"),
                    assignment.unitId());
            if (lockedUnit.isEmpty()) {
                status.setRollbackOnly();
                return false;
            }
            Long latestAssignmentId = jdbcTemplate.query(
                    "SELECT id FROM dispatch_assignments WHERE request_id = ? ORDER BY id DESC LIMIT 1",
                    resultSet -> resultSet.next() ? resultSet.getLong("id") : null,
                    request.id());
            if (latestAssignmentId == null || latestAssignmentId != assignment.assignmentId()) {
                status.setRollbackOnly();
                return false;
            }
            Set<Integer> capacityIds = Set.of(oldFacilityId, newFacility.facilityId());
            if (!lockCapacityRows(capacityIds)) {
                status.setRollbackOnly();
                return false;
            }
            String column = "ICU_BED".equals(bedResource) ? "icu_beds" : "general_beds";
            if (jdbcTemplate.update(
                    "UPDATE hospital_capacity SET " + column + " = " + column +
                            " - 1 WHERE facility_id = ? AND " + column + " > 0",
                    newFacility.facilityId()) != 1) {
                status.setRollbackOnly();
                return false;
            }
            List<Long> oldHoldIds = jdbcTemplate.query(
                    "SELECT id FROM resource_holds WHERE request_id = ? AND facility_id = ? " +
                            "AND resource_type = ? AND hold_status = 'HELD' ORDER BY id FOR UPDATE",
                    (resultSet, rowNumber) -> resultSet.getLong("id"),
                    request.id(), oldFacilityId, bedResource);
            if (oldHoldIds.isEmpty()) {
                status.setRollbackOnly();
                return false;
            }
            for (Long holdId : oldHoldIds) {
                int released = jdbcTemplate.update(
                        "UPDATE resource_holds SET hold_status = 'RELEASED' " +
                                "WHERE id = ? AND hold_status = 'HELD'",
                        holdId);
                if (released != 1) {
                    status.setRollbackOnly();
                    return false;
                }
            }
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            insertHold(request.id(), newFacility.facilityId(), bedResource, null,
                    REQUIRED_HOLD_QTY, now);
            double newPlannedEta = Math.max(0.0, assignment.plannedEtaMins()
                    - routeEta(assignment.leg2()) + newLeg2.etaMins());
            jdbcTemplate.update(
                    "UPDATE dispatch_requests SET dest_facility_id = ? WHERE id = ?",
                    newFacility.facilityId(), request.id());
            jdbcTemplate.update(
                    "UPDATE dispatch_assignments SET target_facility_id = ?, leg2_path_json = ?, " +
                            "planned_eta_mins = ?, reroute_count = reroute_count + 1 WHERE id = ?",
                    newFacility.facilityId(), objectMapper.writeValueAsString(newLeg2),
                    newPlannedEta, assignment.assignmentId());
            logEvent(simRunId, simClockMin, "REDIRECTED", request.id(), assignment.unitId(),
                    Map.of("oldFacilityId", oldFacilityId, "newFacilityId", newFacility.facilityId()));
            return true;
        });
        return Boolean.TRUE.equals(redirected);
    }

    public void handleUnitStatusChange(
            int unitId, Enums.UnitStatus newStatus, String simRunId, double simClockMin) {
        Objects.requireNonNull(newStatus, "newStatus");
        if (newStatus != Enums.UnitStatus.OFFLINE) {
            List<ActiveAssignment> activeAssignments = newStatus == Enums.UnitStatus.EN_ROUTE_DEST
                    ? loadActiveAssignmentsForUnit(unitId) : List.of();
            List<Long> requestIds = activeAssignments.stream()
                    .filter(assignment -> assignment.leg1() != null)
                    .map(ActiveAssignment::requestId).distinct().sorted().toList();
            transactionTemplate.executeWithoutResult(status -> {
                if (!requestIds.isEmpty()) {
                    List<LockedRequest> locked = lockRequests(requestIds);
                    if (locked.size() != requestIds.size()) {
                        status.setRollbackOnly();
                        throw new IllegalStateException("Could not lock active requests for unit status change");
                    }
                }
                int updated = jdbcTemplate.update(
                        "UPDATE fleet_units SET status = ? WHERE id = ?", newStatus.name(), unitId);
                if (updated != 1) {
                    throw new IllegalArgumentException("Unknown fleet unit id: " + unitId);
                }
                if (newStatus == Enums.UnitStatus.EN_ROUTE_DEST) {
                    for (Long requestId : requestIds) {
                        jdbcTemplate.update(
                                "UPDATE dispatch_requests SET status = 'EN_ROUTE_DEST', " +
                                        "pickup_at = COALESCE(pickup_at, NOW(3)) " +
                                        "WHERE id = ? AND status = 'EN_ROUTE_PICKUP'",
                                requestId);
                    }
                }
            });
            return;
        }
        List<ActiveAssignment> activeAssignments = loadActiveAssignmentsForUnit(unitId);
        List<Long> requestIds = activeAssignments.stream().map(ActiveAssignment::requestId).distinct().sorted().toList();
        transactionTemplate.executeWithoutResult(status -> {
            if (!requestIds.isEmpty()) {
                List<LockedRequest> locked = lockRequests(requestIds);
                if (locked.size() != requestIds.size()) {
                    status.setRollbackOnly();
                    throw new IllegalStateException("Could not lock all active requests for unit status change");
                }
            }
            List<Integer> lockedUnit = jdbcTemplate.query(
                    "SELECT id FROM fleet_units WHERE id = ? FOR UPDATE",
                    (resultSet, rowNumber) -> resultSet.getInt("id"),
                    unitId);
            if (lockedUnit.isEmpty()) {
                throw new IllegalArgumentException("Unknown fleet unit id: " + unitId);
            }
            jdbcTemplate.update("UPDATE fleet_units SET status = ? WHERE id = ?", newStatus.name(), unitId);
            if (newStatus == Enums.UnitStatus.OFFLINE) {
                for (ActiveAssignment assignment : activeAssignments) {
                    jdbcTemplate.update(
                            "UPDATE dispatch_requests SET status = 'QUEUED', assigned_at = NULL, pickup_at = NULL " +
                                    "WHERE id = ? AND status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST')",
                            assignment.requestId());
                }
            }
        });

        for (ActiveAssignment assignment : activeAssignments) {
            releaseHoldsForRequest(assignment.requestId());
            graphRouterService.releaseActiveEdges(concatEdges(assignment.leg1(), assignment.leg2()));
            RequestRow request = loadRequest(assignment.requestId());
            if (request == null || !"QUEUED".equals(request.status())) {
                continue;
            }
            DispatchOutcome outcome = dispatchQueuedRequest(
                    request.id(), Set.of(unitId), Enums.EngineMode.DIJKSTRA, simRunId, simClockMin);
            logEvent(simRunId, simClockMin, "OFFLINE_REASSIGNED",
                    request.id(), unitId, Map.of(
                            "assigned", outcome.assigned(),
                            "newUnitId", outcome.unitId() == null ? -1 : outcome.unitId()));
        }
    }

    public List<NearbyFacilityItem> findNearbyFacilities(
            double lat, double lng, String mode, String bedType, String bloodGroup) {
        if (!Double.isFinite(lat) || !Double.isFinite(lng) || lat < -90.0 || lat > 90.0
                || lng < -180.0 || lng > 180.0) {
            throw new IllegalArgumentException("Latitude or longitude is out of range");
        }
        boolean emergencyMode;
        if ("emergency".equalsIgnoreCase(mode)) {
            emergencyMode = true;
        } else if ("non_emergency".equalsIgnoreCase(mode)) {
            emergencyMode = false;
        } else {
            throw new IllegalArgumentException("Mode must be 'emergency' or 'non_emergency'");
        }
        String requestedBedColumn = emergencyMode && bedType != null && !bedType.isBlank()
                ? bedColumn(bedType) : null;
        String requestedBloodCode = bloodGroup == null || bloodGroup.isBlank()
                ? "" : inventoryItemCode(bloodGroup);
        int originJunctionId = graphRouterService.nearestJunctionId(lat, lng);
        if (originJunctionId < 0) {
            return List.of();
        }
        String facilityPredicate = emergencyMode
                ? "f.facility_type = 'HOSPITAL'"
                : "f.facility_type IN ('CLINIC', 'BLOOD_BANK', 'PHARMACY')";
        List<NearbyCandidate> candidates = jdbcTemplate.query(
                "SELECT f.id, f.name, f.facility_type, f.zone, f.junction_id, j.lat, j.lng, f.phone, " +
                        "f.is_24x7, f.last_reported_at, hc.trauma_level, hc.icu_beds, hc.general_beds, " +
                        "EXISTS (SELECT 1 FROM supply_inventory si WHERE si.facility_id = f.id " +
                        "AND si.item_category = 'BLOOD' AND si.qty_available > 0 " +
                        "AND (? = '' OR si.item_code = ?)) AS blood_available " +
                        "FROM facilities f JOIN junctions j ON j.id = f.junction_id " +
                        "LEFT JOIN hospital_capacity hc ON hc.facility_id = f.id WHERE " + facilityPredicate +
                        " ORDER BY f.id",
                (resultSet, rowNumber) -> new NearbyCandidate(
                        resultSet.getInt("id"),
                        resultSet.getString("name"),
                        Enums.FacilityType.valueOf(resultSet.getString("facility_type")),
                        resultSet.getString("zone"),
                        resultSet.getInt("junction_id"),
                        resultSet.getDouble("lat"),
                        resultSet.getDouble("lng"),
                        resultSet.getString("phone"),
                        resultSet.getBoolean("is_24x7"),
                        nullableInt(resultSet, "trauma_level"),
                        nullableInt(resultSet, "icu_beds"),
                        nullableInt(resultSet, "general_beds"),
                        resultSet.getBoolean("blood_available"),
                        resultSet.getTimestamp("last_reported_at") == null
                                || resultSet.getTimestamp("last_reported_at").toLocalDateTime()
                                .isBefore(LocalDateTime.now().minusMinutes(15))),
                requestedBloodCode, requestedBloodCode);
        List<NearbyFacilityItem> result = new ArrayList<>();
        for (NearbyCandidate candidate : candidates) {
            if (requestedBedColumn != null) {
                Integer availableBeds = "icu_beds".equals(requestedBedColumn)
                        ? candidate.icuBeds() : candidate.generalBeds();
                if (availableBeds == null || availableBeds <= 0) {
                    continue;
                }
            }
            if (!requestedBloodCode.isEmpty() && !candidate.bloodAvailable()) {
                continue;
            }
            RouteResult route = graphRouterService.findRoute(
                    originJunctionId, candidate.junctionId(), Enums.EngineMode.DIJKSTRA);
            if (!route.reachable()) {
                continue;
            }
            result.add(new NearbyFacilityItem(candidate.facilityId(), candidate.name(),
                    candidate.facilityType(), candidate.zone(), candidate.junctionId(),
                    candidate.lat(), candidate.lng(), candidate.phone(), candidate.is24x7(),
                    candidate.traumaLevel(), candidate.icuBeds(), candidate.generalBeds(),
                    candidate.bloodAvailable(), candidate.isStale(), route));
        }
        return result.stream().sorted(Comparator.comparingDouble(item -> item.route().etaMins())).toList();
    }

    private List<ActiveAssignment> loadActiveAssignments() {
        return jdbcTemplate.query(
                "SELECT da.id AS assignment_id, da.request_id, da.unit_id, u.call_sign, " +
                        "da.target_facility_id, da.leg1_path_json, da.leg2_path_json, " +
                        "da.planned_eta_mins, da.engine_mode FROM dispatch_assignments da " +
                        "JOIN dispatch_requests dr ON dr.id = da.request_id " +
                        "JOIN fleet_units u ON u.id = da.unit_id " +
                                "WHERE dr.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST') " +
                                "AND da.id = (SELECT MAX(last_assignment.id) FROM dispatch_assignments last_assignment " +
                                "WHERE last_assignment.request_id = dr.id) ORDER BY da.id",
                (resultSet, rowNumber) -> mapActiveAssignment(resultSet));
    }

    private List<ActiveAssignment> loadAssignmentsForTarget(int facilityId) {
        return jdbcTemplate.query(
                "SELECT da.id AS assignment_id, da.request_id, da.unit_id, u.call_sign, " +
                        "da.target_facility_id, da.leg1_path_json, da.leg2_path_json, " +
                        "da.planned_eta_mins, da.engine_mode FROM dispatch_assignments da " +
                        "JOIN dispatch_requests dr ON dr.id = da.request_id " +
                        "JOIN fleet_units u ON u.id = da.unit_id " +
                        "WHERE da.target_facility_id = ? AND dr.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST') " +
                                "AND da.id = (SELECT MAX(last_assignment.id) FROM dispatch_assignments last_assignment " +
                                "WHERE last_assignment.request_id = dr.id) " +
                        "ORDER BY da.id",
                (resultSet, rowNumber) -> mapActiveAssignment(resultSet),
                facilityId);
    }

    private List<ActiveAssignment> loadActiveAssignmentsForUnit(int unitId) {
        return jdbcTemplate.query(
                "SELECT da.id AS assignment_id, da.request_id, da.unit_id, u.call_sign, " +
                        "da.target_facility_id, da.leg1_path_json, da.leg2_path_json, " +
                        "da.planned_eta_mins, da.engine_mode FROM dispatch_assignments da " +
                        "JOIN dispatch_requests dr ON dr.id = da.request_id " +
                        "JOIN fleet_units u ON u.id = da.unit_id " +
                        "WHERE da.unit_id = ? AND dr.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST') " +
                                "AND da.id = (SELECT MAX(last_assignment.id) FROM dispatch_assignments last_assignment " +
                                "WHERE last_assignment.request_id = dr.id) " +
                        "ORDER BY da.id",
                (resultSet, rowNumber) -> mapActiveAssignment(resultSet),
                unitId);
    }

    private ActiveAssignment mapActiveAssignment(ResultSet resultSet) throws SQLException {
        Number target = (Number) resultSet.getObject("target_facility_id");
        return new ActiveAssignment(
                resultSet.getLong("assignment_id"),
                resultSet.getLong("request_id"),
                resultSet.getInt("unit_id"),
                resultSet.getString("call_sign"),
                target == null ? null : target.intValue(),
                readRoute(resultSet.getString("leg1_path_json")),
                readRoute(resultSet.getString("leg2_path_json")),
                resultSet.getDouble("planned_eta_mins"),
                Enums.EngineMode.valueOf(resultSet.getString("engine_mode")));
    }

    private RouteResult routeBetween(RouteResult route, Enums.EngineMode engineMode) {
        if (route == null || route.nodeIds().isEmpty()) {
            return null;
        }
        return graphRouterService.findRoute(route.nodeIds().get(0),
                route.nodeIds().get(route.nodeIds().size() - 1), engineMode);
    }

    private static double routeEta(RouteResult route) {
        return route == null ? 0.0 : route.etaMins();
    }

    private static Integer nullableInt(ResultSet resultSet, String column) throws SQLException {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet resultSet, String column) throws SQLException {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    private static Double nullableDouble(ResultSet resultSet, String column) throws SQLException {
        double value = resultSet.getDouble(column);
        return resultSet.wasNull() ? null : value;
    }

    private record RequestRow(
            long id,
            Enums.RequestType requestType,
            Enums.PriorityTier priorityTier,
            int originJunctionId,
            Integer destFacilityId,
            String reqAmbType,
            String reqBedType,
            String reqItemCode,
            boolean coldChainRequired,
            String status,
            LocalDateTime createdAt) {
    }

    private record UnitCandidate(
            int unitId,
            String callSign,
            int currentJunctionId,
            Long preemptedRequestId,
            List<Integer> preemptedEdgeIds) {
    }

    private record ActiveTransferUnit(
            int unitId,
            String callSign,
            int currentJunctionId,
            String unitStatus,
            long activeRequestId,
            Enums.PriorityTier priorityTier,
            Enums.RequestType requestType) {
    }

    private record HospitalCandidate(
            int facilityId,
            String name,
            int junctionId,
            int traumaLevel,
            int icuBeds,
            int generalBeds,
            LocalDateTime lastReportedAt) {
    }

    private record SupplySource(
            int facilityId,
            String name,
            int junctionId,
            double avgPrepMins,
            boolean hasColdChain,
            int qtyAvailable) {
    }

    private record Destination(int facilityId, String name, int junctionId) {
    }

    private record Candidate(
            int unitId,
            String unitCallSign,
            int currentJunctionId,
            Integer sourceFacilityId,
            Integer targetFacilityId,
            String targetFacilityName,
            RouteResult leg1,
            RouteResult leg2,
            double totalScoreMins,
            String resourceType,
            String itemCode,
            int resourceFacilityId,
            String extraItemCode,
            Integer extraInventoryFacilityId,
            ExplainableScorecard scorecard,
            Long preemptedRequestId,
            List<Integer> preemptedEdgeIds,
            List<Integer> activeEdgeIds,
            Enums.EngineMode engineMode) {
    }

    private record LockedRequest(
            long id,
            String status,
            Enums.RequestType requestType,
            Enums.PriorityTier priorityTier) {
    }

    private record HoldRow(long id, int facilityId, String resourceType, String itemCode, int qty) {
    }

    private record InventoryKey(int facilityId, String itemCode) {
    }

    private record AttemptResult(long assignmentId, Long preemptedRequestId, String status, String message) {
    }

    private record ActiveAssignment(
            long assignmentId,
            long requestId,
            int unitId,
            String unitCallSign,
            Integer targetFacilityId,
            RouteResult leg1,
            RouteResult leg2,
            double plannedEtaMins,
            Enums.EngineMode engineMode) {
    }

    private record NearbyCandidate(
            int facilityId,
            String name,
            Enums.FacilityType facilityType,
            String zone,
            int junctionId,
            double lat,
            double lng,
            String phone,
            boolean is24x7,
            Integer traumaLevel,
            Integer icuBeds,
            Integer generalBeds,
            boolean bloodAvailable,
            boolean isStale) {
    }

    private record SelectedUnit(int id, String status, String unitClass) {
    }

    private record DynamicUnit(
            int id,
            String callSign,
            String unitClass,
            String driverName,
            String driverPhone,
            String nurseName,
            Integer stationFacilityId) {
    }

    private record DynamicHospitalRequest(
            String workflowStatus,
            Integer ambulanceId,
            Integer hospitalId,
            String hospitalName,
            String hospitalPhone,
            Double hospitalLat,
            Double hospitalLng,
            Double distanceKm,
            String routeCoordsJson,
            Double patientLat,
            Double patientLng) {
    }

    private record TrafficEndpoints(
            Double hospitalLat,
            Double hospitalLng,
            Double patientLat,
            Double patientLng) {
    }

    private record UnitIdentity(
            int id,
            String callSign,
            String unitClass,
            String driverName,
            String driverPhone,
            String nurseName) {
    }

    private record HospitalRequestState(String workflowStatus, Integer ambulanceId, int originJunctionId) {
    }

    private record HospitalCompletionState(
            String workflowStatus, Integer ambulanceId, Integer destFacilityId,
            Double hospitalLat, Double hospitalLng) {
    }

    private record GpsDispatchState(
            String workflowStatus, Timestamp conditionSince, Double patientLat, Double patientLng,
            Double hospitalLat, Double hospitalLng, double originLat, double originLng) {
    }

    private record BoardingRoute(double hospitalLat, double hospitalLng, double patientLat, double patientLng) {
    }

    private record PatientDetailsOwner(Long patientUserId, String guestSessionId, String workflowStatus) {
    }

    private record WorkflowTransition(int updatedRows, Integer ambulanceId) {
    }

    private record HospitalRouting(
            String hospitalName,
            String hospitalPhone,
            Double hospitalLat,
            Double hospitalLng,
            Double distanceKm,
            String routeCoordsJson,
            Double patientLat,
            Double patientLng,
            String fallbackName,
            String fallbackPhone,
            Double fallbackLat,
            Double fallbackLng) {
    }

    private record PaymentRequestState(String workflowStatus, String paymentStatus) {
    }

    private record EscalationRequest(
            String workflowStatus,
            int originJunctionId,
            Integer hospitalId,
            String bedType,
            Double patientLat,
            Double patientLng) {
    }

    private record CancelRequest(Integer ambulanceId, String workflowStatus) {
    }
}
