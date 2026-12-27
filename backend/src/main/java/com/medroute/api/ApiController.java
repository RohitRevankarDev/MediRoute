package com.medroute.api;

import com.medroute.config.LiveWebSocketHandler;
import com.medroute.config.AppProperties;
import com.medroute.auth.AuthModels.PatientDetailsRequest;
import com.medroute.auth.AuthModels.ProfileUpdateRequest;
import com.medroute.auth.AuthModels.UserProfile;
import com.medroute.auth.AuthService;
import com.medroute.auth.CurrentUser;
import com.medroute.data.DemoFleetService;
import com.medroute.dispatch.DispatchService;
import com.medroute.model.DispatchModels.CreateRequestCommand;
import com.medroute.model.DispatchModels.DispatchOutcome;
import com.medroute.model.DispatchModels.HospitalAssignment;
import com.medroute.model.DispatchModels.HospitalDestination;
import com.medroute.model.DispatchModels.NearbyFacilityItem;
import com.medroute.model.DispatchModels.PatientRequestDetails;
import com.medroute.model.DispatchModels.RerouteAlert;
import com.medroute.model.Enums;
import com.medroute.routing.TrafficRoutingService;
import com.medroute.routing.RealPlacesLookupService;
import com.medroute.sim.BenchmarkService;
import com.medroute.sim.SimulationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class ApiController {
    private static final System.Logger LOGGER =
            System.getLogger(ApiController.class.getName());
    private final JdbcTemplate jdbcTemplate;
    private final AppProperties appProperties;
    private final DispatchService dispatchService;
    private final SimulationService simulationService;
    private final BenchmarkService benchmarkService;
    private final LiveWebSocketHandler liveWebSocketHandler;
    private final DemoFleetService demoFleetService;
    private final AuthService authService;
    private final TrafficRoutingService trafficRoutingService;
    private final RealPlacesLookupService realPlacesLookupService;

    public ApiController(
            JdbcTemplate jdbcTemplate,
            AppProperties appProperties,
            DispatchService dispatchService,
            SimulationService simulationService,
            BenchmarkService benchmarkService,
            LiveWebSocketHandler liveWebSocketHandler,
            DemoFleetService demoFleetService,
            AuthService authService,
            TrafficRoutingService trafficRoutingService,
            RealPlacesLookupService realPlacesLookupService) {
        this.jdbcTemplate = jdbcTemplate;
        this.appProperties = appProperties;
        this.dispatchService = dispatchService;
        this.simulationService = simulationService;
        this.benchmarkService = benchmarkService;
        this.liveWebSocketHandler = liveWebSocketHandler;
        this.demoFleetService = demoFleetService;
        this.authService = authService;
        this.trafficRoutingService = trafficRoutingService;
        this.realPlacesLookupService = realPlacesLookupService;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        boolean connected;
        try {
            connected = Integer.valueOf(1).equals(
                    jdbcTemplate.queryForObject("SELECT 1", Integer.class));
        } catch (DataAccessException exception) {
            connected = false;
        }
        return Map.of(
                "status", connected ? "UP" : "DEGRADED",
                "appBrand", appProperties.getBrandName(),
                "dbConnected", connected);
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        return simulationService.getFullStateSnapshot();
    }

    @GetMapping("/hospital/state")
    public Map<String, Object> hospitalState(Authentication authentication) {
        CurrentUser caller = requireCaller(authentication);
        return simulationService.getHospitalDeskSnapshot(hospitalScope(caller));
    }

    @GetMapping("/city")
    public Map<String, Object> publicCity() {
        return simulationService.getPublicCitySnapshot();
    }

    @GetMapping("/nearby")
    public List<NearbyFacilityItem> nearby(
            @RequestParam double lat,
            @RequestParam double lng,
            @RequestParam String mode,
            @RequestParam(required = false) String bedType,
            @RequestParam(required = false) String bloodGroup) {
        return dispatchService.findNearbyFacilities(lat, lng, mode, bedType, bloodGroup);
    }

    @GetMapping("/real-places/nearby")
    public List<com.medroute.routing.RealPlace> nearbyRealPlaces(
            @RequestParam double lat,
            @RequestParam double lng,
            @RequestParam String mode) {
        List<com.medroute.routing.RealPlace> places = realPlacesLookupService.findNearby(lat, lng, mode);
        if (!places.isEmpty()) return places;

        List<com.medroute.routing.RealPlace> storedFacilities = dispatchService
                .findNearbyFacilities(lat, lng, mode, null, null).stream()
                .filter(facility -> haversineKm(lat, lng, facility.lat(), facility.lng()) <= 50)
                .map(facility -> new com.medroute.routing.RealPlace(
                        "CITY_GRAPH/" + facility.facilityId(),
                        facility.name(),
                        facility.facilityType(),
                        facility.lat(),
                        facility.lng(),
                        facility.phone(),
                        facility.zone(),
                        50,
                        facility.facilityType() == Enums.FacilityType.HOSPITAL ? "HOSPITAL" : "HEALTH_CENTRE",
                        "CITY_GRAPH"))
                .toList();
        if (!storedFacilities.isEmpty()) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "Nearby lookup source=CITY_GRAPH fallback for {0},{1}; {2} stored facilities remain within 50 km",
                    lat, lng, storedFacilities.size());
        }
        if (!storedFacilities.isEmpty()) return storedFacilities;

        // Clearly labelled demo-only locations keep the Hubballi default demo usable
        // when the configured graph is in another region and Overpass is unavailable.
        if ("emergency".equalsIgnoreCase(mode) && haversineKm(lat, lng, 15.3647, 75.1240) <= 50) {
            return List.of(
                    demoFallbackHospital("hubballi-demo-1", "Hubballi Demo Hospital · Central", 15.3647, 75.1240),
                    demoFallbackHospital("hubballi-demo-2", "Hubballi Demo Hospital · Vidya Nagar", 15.3698, 75.1310),
                    demoFallbackHospital("hubballi-demo-3", "Hubballi Demo Hospital · Gokul Road", 15.3585, 75.1420),
                    demoFallbackHospital("hubballi-demo-4", "Dharwad Demo Hospital · Jubilee Circle", 15.4589, 75.0078));
        }
        return List.of();
    }

    private static com.medroute.routing.RealPlace demoFallbackHospital(
            String id, String name, double lat, double lng) {
        return new com.medroute.routing.RealPlace(id, name, Enums.FacilityType.HOSPITAL,
                lat, lng, null, "Hubballi–Dharwad demo region · fallback location", 50,
                "DEMO_FALLBACK", "DEMO_FALLBACK");
    }

    private static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double latDelta = Math.toRadians(lat2 - lat1);
        double lngDelta = Math.toRadians(lng2 - lng1);
        double a = Math.sin(latDelta / 2) * Math.sin(latDelta / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(lngDelta / 2) * Math.sin(lngDelta / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    @GetMapping("/traffic/status")
    public Map<String, Object> trafficStatus() {
        return trafficRoutingService.status();
    }

    @GetMapping("/traffic/route")
    public com.medroute.routing.TrafficRoute trafficRoute(
            @RequestParam double originLat,
            @RequestParam double originLng,
            @RequestParam double destinationLat,
            @RequestParam double destinationLng) {
        return trafficRoutingService.route(originLat, originLng, destinationLat, destinationLng);
    }

    @GetMapping("/traffic/tiles/{z}/{x}/{y}")
    public ResponseEntity<byte[]> trafficTile(
            @PathVariable int z, @PathVariable int x, @PathVariable int y) {
        Optional<byte[]> tile = trafficRoutingService.trafficTile(z, x, y);
        if (tile.isEmpty()) return ResponseEntity.noContent().build();
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .cacheControl(CacheControl.maxAge(60, TimeUnit.SECONDS).cachePublic())
                .body(tile.get());
    }

    @PostMapping({"/requests", "/dispatch"})
    public ResponseEntity<DispatchOutcome> createRequest(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateRequestBody body,
            Authentication authentication) {
        CurrentUser caller = CurrentUser.from(authentication);
        if (caller == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Verify your mobile number before booking.");
        }
        PatientRequestDetails patientDetails = patientRequestDetails(body, caller);
        if ("PATIENT".equals(caller.role())) {
            if (!authService.hasVerifiedPhone(caller.id())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Verify your mobile number before booking.");
            }
            DispatchOutcome existing = dispatchService.findActivePatientRequest(
                    caller.id(), patientDetails.patientContactPhone());
            if (existing != null) return ResponseEntity.accepted().body(existing);
        }
        requireKnownEntity("SELECT COUNT(*) FROM junctions WHERE id = ?",
                body.originJunctionId(), "Origin junction");
        String key = idempotencyKey == null ? UUID.randomUUID().toString() : idempotencyKey;
        Enums.EngineMode engineMode = body.engineMode() == null
                ? simulationService.getActiveEngineMode() : body.engineMode();
        CreateRequestCommand command = new CreateRequestCommand(
                key, body.requestType(), body.priorityTier(), body.originJunctionId(),
                body.destFacilityId(), body.reqAmbType(), body.reqBedType(), body.reqItemCode(),
                Boolean.TRUE.equals(body.coldChainRequired()), engineMode,
                simulationService.getSimRunId(), simulationService.getSimClockMin());
        DispatchOutcome outcome;
        if (Boolean.TRUE.equals(body.hospitalDeskFlow())) {
            if (body.patientLat() == null || body.patientLng() == null || body.clientSessionId() == null) {
                throw new IllegalArgumentException(
                        "Hospital desk requests require patient coordinates and a client session id");
            }
            outcome = dispatchService.createHospitalRequest(command, body.clientSessionId(),
                    body.patientLat(), body.patientLng(), body.accuracyMeters(),
                    body.hospital() == null ? null : new HospitalDestination(
                            body.hospital().placeId(), body.hospital().source(), body.hospital().name(),
                            body.hospital().phone(), body.hospital().lat(), body.hospital().lng(),
                            body.hospital().distanceKm() == null ? 0.0 : body.hospital().distanceKm(),
                            body.hospital().etaSeconds() == null ? 0 : body.hospital().etaSeconds(),
                            body.hospital().routeCoords()), patientDetails);
        } else {
            outcome = dispatchService.createAndDispatchRequest(command, Set.of(), patientDetails);
        }
        if (!outcome.duplicate()) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("requestId", outcome.requestId());
            event.put("status", outcome.status());
            event.put("assigned", outcome.assigned());
            event.put("unitId", outcome.unitId());
            event.put("targetFacilityId", outcome.targetFacilityId());
            event.put("linkedBloodRequestId", outcome.linkedBloodRequestId());
            dispatchService.logEvent(command.simRunId(), command.simClockMin(), "REQUEST_CREATED",
                    outcome.requestId(), outcome.unitId(), event);
        }
        liveWebSocketHandler.broadcast("sim_event", outcome);
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return ResponseEntity.accepted().body(outcome);
    }

    @GetMapping("/requests/hospital")
    public List<Map<String, Object>> hospitalRequests(Authentication authentication) {
        CurrentUser caller = requireCaller(authentication);
        Integer hospitalId = hospitalScope(caller);
        return simulationService.getHospitalDeskRequests(hospitalId);
    }

    @GetMapping("/requests/active")
    public Map<String, Object> activeRequest(
            @RequestParam(required = false) String clientSessionId,
            @RequestParam(required = false) String guestSessionId,
            Authentication authentication) {
        if (clientSessionId != null && (clientSessionId.isBlank() || clientSessionId.length() > 80)) {
            throw new IllegalArgumentException("A valid client session id is required");
        }
        CurrentUser caller = CurrentUser.from(authentication);
        if (caller != null && "PATIENT".equals(caller.role())) {
            return simulationService.getActiveDispatchForSession(clientSessionId, caller.id(), null);
        }
        if (caller == null) {
            requireGuestSessionId(guestSessionId);
            if (clientSessionId == null || !guestSessionId.equals(clientSessionId)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No dispatch was found for this session.");
            }
            return simulationService.getActiveDispatchForSession(clientSessionId, null, guestSessionId);
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Patient access is required.");
    }

    @PatchMapping("/requests/{requestId}/accept")
    public Map<String, Object> acceptHospitalRequest(
            @PathVariable long requestId,
            @Valid @RequestBody(required = false) HospitalAssignmentBody body,
            Authentication authentication) {
        requireHospitalRequestScope(requestId, requireCaller(authentication));
        HospitalAssignment assignment = body == null ? null : new HospitalAssignment(
                body.ambulanceId(), body.vehicleNumber(), body.ambulanceType(),
                body.driverName(), body.driverPhone(), body.nurseName());
        try {
            DispatchOutcome outcome = dispatchService.acceptHospitalRequest(
                    requestId, assignment, simulationService.getActiveEngineMode(),
                    simulationService.getSimRunId(), simulationService.getSimClockMin());
            if (!outcome.assigned()) {
                throw new IllegalStateException(outcome.message() == null
                        ? "No ambulance is currently available for this request" : outcome.message());
            }
            Map<String, Object> track = simulationService.getTrackPayload(requestId);
            liveWebSocketHandler.broadcast("dispatch_update", simulationService.getDispatchUpdatePayload(requestId));
            liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
            return track;
        } catch (RuntimeException exception) {
            LOGGER.log(System.Logger.Level.ERROR,
                    "Hospital Desk Accept failed for dispatch " + requestId, exception);
            throw exception;
        }
    }

    @PatchMapping("/requests/{requestId}/simulation-speed")
    public Map<String, Object> updateSimulationSpeed(
            @PathVariable long requestId,
            @Valid @RequestBody SimulationSpeedBody body,
            Authentication authentication) {
        requireHospitalRequestScope(requestId, requireCaller(authentication));
        dispatchService.updateHospitalSimulationSpeed(requestId, body.multiplier());
        Map<String, Object> track = simulationService.getTrackPayload(requestId);
        liveWebSocketHandler.broadcast("dispatch_update", track);
        return track;
    }

    @PatchMapping("/requests/{requestId}/decline")
    public Map<String, Object> declineHospitalRequest(
            @PathVariable long requestId, Authentication authentication) {
        requireHospitalRequestScope(requestId, requireCaller(authentication));
        String workflowStatus = dispatchService.escalateHospitalRequest(
                requestId, simulationService.getSimRunId(), simulationService.getSimClockMin());
        Map<String, Object> track = simulationService.getTrackPayload(requestId);
        liveWebSocketHandler.broadcast("dispatch_update", simulationService.getDispatchUpdatePayload(requestId));
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return Map.of("workflowStatus", workflowStatus, "dispatch", track);
    }

    @PatchMapping("/requests/{requestId}/status")
    public Map<String, Object> advanceHospitalRequest(
            @PathVariable long requestId,
            @Valid @RequestBody HospitalStatusBody body,
            Authentication authentication) {
        requireHospitalRequestScope(requestId, requireCaller(authentication));
        dispatchService.advanceHospitalRequest(requestId, body.status());
        Map<String, Object> track = simulationService.getTrackPayload(requestId);
        liveWebSocketHandler.broadcast("dispatch_update", simulationService.getDispatchUpdatePayload(requestId));
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return track;
    }

    @PostMapping("/requests/{requestId}/telemetry")
    public Map<String, Object> hospitalVehicleTelemetry(
            @PathVariable long requestId,
            @Valid @RequestBody HospitalVehicleTelemetryBody body,
            Authentication authentication) {
        requireHospitalRequestScope(requestId, requireCaller(authentication));
        dispatchService.recordHospitalVehicleLocation(requestId, body.latitude(), body.longitude(),
                body.speedKmh(), Boolean.TRUE.equals(body.routeComplete()));
        Map<String, Object> track = simulationService.getTrackPayload(requestId);
        liveWebSocketHandler.broadcast("dispatch_update", simulationService.getDispatchUpdatePayload(requestId));
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return track;
    }

    @PatchMapping("/requests/{requestId}/payment")
    public Map<String, Object> updateHospitalPayment(
            @PathVariable long requestId,
            @Valid @RequestBody HospitalPaymentBody body,
            @RequestParam(required = false) String guestSessionId,
            Authentication authentication) {
        requireOwnerOrStaff(requestId, authentication, guestSessionId);
        dispatchService.updateHospitalPaymentStatus(requestId, body.status());
        Map<String, Object> track = simulationService.getTrackPayload(requestId);
        liveWebSocketHandler.broadcast("dispatch_update", simulationService.getDispatchUpdatePayload(requestId));
        return track;
    }

    @PostMapping("/requests/{requestId}/cancel")
    public Map<String, Object> cancelHospitalRequest(
            @PathVariable long requestId,
            @RequestParam(required = false) String guestSessionId,
            @Valid @RequestBody(required = false) CancelDispatchBody body,
            Authentication authentication) {
        requireOwnerOrStaff(requestId, authentication, guestSessionId);
        dispatchService.cancelHospitalRequest(requestId, body == null ? null : body.reason());
        Map<String, Object> track = simulationService.getTrackPayload(requestId);
        liveWebSocketHandler.broadcast("dispatch_update", simulationService.getDispatchUpdatePayload(requestId));
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return track;
    }

    @PostMapping("/dispatch/{requestId}/cancel")
    public Map<String, Object> cancelPatientDispatch(
            @PathVariable long requestId,
            @Valid @RequestBody(required = false) CancelDispatchBody body,
            Authentication authentication) {
        CurrentUser caller = requireCaller(authentication);
        if (!"PATIENT".equals(caller.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the patient can cancel this dispatch.");
        }
        requirePatientOwner(requestId, caller, null);
        dispatchService.cancelHospitalRequest(requestId, body == null ? null : body.reason());
        Map<String, Object> track = simulationService.getTrackPayload(requestId);
        liveWebSocketHandler.broadcast("dispatch_update", simulationService.getDispatchUpdatePayload(requestId));
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return track;
    }

    @GetMapping("/track/{requestId}")
    public Map<String, Object> track(
            @PathVariable long requestId,
            @RequestParam(required = false) String guestSessionId,
            Authentication authentication) {
        requireOwnerOrStaff(requestId, authentication, guestSessionId);
        Map<String, Object> payload = simulationService.getTrackPayload(requestId);
        if (payload.isEmpty()) {
            throw new NoSuchElementException("Dispatch request " + requestId + " was not found");
        }
        return payload;
    }

    @PatchMapping("/requests/{requestId}/patient-details")
    public Map<String, Object> updatePatientDetails(
            @PathVariable long requestId,
            @RequestParam(required = false) String guestSessionId,
            @Valid @RequestBody PatientDetailsRequest body,
            Authentication authentication) {
        CurrentUser caller = CurrentUser.from(authentication);
        if (caller == null || !"PATIENT".equals(caller.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Patient access is required.");
        }
        UserProfile profile = authService.getProfile(caller.id());
        PatientRequestDetails details = new PatientRequestDetails(caller.id(), null,
                profile.fullName(), profile.phone(), null, body.patientGateNote());
        requirePatientOwner(requestId, caller, details.guestSessionId());
        dispatchService.updatePatientDetails(requestId, details);
        Map<String, Object> track = simulationService.getTrackPayload(requestId);
        liveWebSocketHandler.broadcast("dispatch_update", simulationService.getDispatchUpdatePayload(requestId));
        return track;
    }

    @GetMapping("/requests/my-history")
    public List<Map<String, Object>> patientHistory(Authentication authentication) {
        CurrentUser caller = requireCaller(authentication);
        if (!"PATIENT".equals(caller.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Patient access is required.");
        }
        return simulationService.getPatientHistory(caller.id());
    }

    @PatchMapping("/roads/{roadId}/toggle-block")
    public Map<String, Object> toggleRoad(
            @PathVariable int roadId,
            @Valid @RequestBody(required = false) RoadUpdateBody body) {
        var current = simulationService.getGraphSnapshot().edgesById().get(roadId);
        if (current == null) {
            throw new NoSuchElementException("Road " + roadId + " was not found");
        }
        boolean blocked = body == null || body.isBlocked() == null
                ? !current.isBlocked() : body.isBlocked();
        double trafficMultiplier = body == null || body.trafficMultiplier() == null
                ? current.trafficMultiplier() : body.trafficMultiplier();
        List<RerouteAlert> alerts = dispatchService.handleRoadUpdate(
                roadId, blocked, trafficMultiplier,
                simulationService.getSimRunId(), simulationService.getSimClockMin());
        broadcastAlerts(alerts);
        Map<String, Object> response = Map.of("roadId", roadId, "isBlocked", blocked,
                "trafficMultiplier", trafficMultiplier, "rerouteAlerts", alerts);
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return response;
    }

    @PatchMapping("/hospitals/{facilityId}/capacity")
    public Map<String, Object> updateCapacity(
            @PathVariable int facilityId,
            @Valid @RequestBody(required = false) CapacityUpdateBody body) {
        Integer hospitalCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM facilities f JOIN hospital_capacity hc ON hc.facility_id = f.id " +
                        "WHERE f.id = ? AND f.facility_type = 'HOSPITAL'",
                Integer.class, facilityId);
        if (hospitalCount == null || hospitalCount == 0) {
            throw new NoSuchElementException("Hospital " + facilityId + " was not found");
        }
        CapacityUpdateBody update = body == null ? new CapacityUpdateBody(null, null, false) : body;
        List<RerouteAlert> alerts = dispatchService.handleHospitalCapacityChange(
                facilityId, update.icuBeds(), update.generalBeds(), update.markStale(),
                simulationService.getSimRunId(), simulationService.getSimClockMin());
        broadcastAlerts(alerts);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("facilityId", facilityId);
        response.put("icuBeds", update.icuBeds());
        response.put("generalBeds", update.generalBeds());
        response.put("markStale", update.markStale());
        response.put("rerouteAlerts", alerts);
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return response;
    }

    @PatchMapping("/units/{unitId}/status")
    public Map<String, Object> updateUnitStatus(
            @PathVariable int unitId, @Valid @RequestBody UnitStatusBody body) {
        requireKnownEntity("SELECT COUNT(*) FROM fleet_units WHERE id = ?", unitId, "Fleet unit");
        dispatchService.handleUnitStatusChange(unitId, body.status(),
                simulationService.getSimRunId(), simulationService.getSimClockMin());
        Map<String, Object> event = Map.of("unitId", unitId, "status", body.status().name());
        liveWebSocketHandler.broadcast("sim_event", event);
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return event;
    }

    @PostMapping("/dev/fleet/reset")
    public Map<String, Object> resetDemoFleet() {
        if (!appProperties.isDemoToolsEnabled()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Demo fleet tools are disabled");
        }
        int released = demoFleetService.resetStaleUnits();
        Map<String, Object> result = Map.of(
                "releasedStaleUnits", released,
                "activeRidesUntouched", true);
        liveWebSocketHandler.broadcast("state_snapshot", simulationService.getFullStateSnapshot());
        return result;
    }

    @PostMapping("/sim/control")
    public Map<String, Object> control(@Valid @RequestBody SimulationControlBody body) {
        return simulationService.control(body.action(), body.speed(), body.rushHour(), body.engineMode());
    }

    @GetMapping("/replay/{simRunId}")
    public List<Map<String, Object>> replay(@PathVariable String simRunId) {
        return simulationService.getReplayEvents(simRunId);
    }

    @PostMapping("/benchmark/run")
    public Map<String, Object> benchmark() {
        return benchmarkService.runBenchmark();
    }

    @GetMapping("/export/{simRunId}")
    public ResponseEntity<byte[]> export(
            @PathVariable String simRunId,
            @RequestParam(defaultValue = "json") String format) {
        String content = simulationService.exportRun(simRunId, format);
        boolean csv = "csv".equalsIgnoreCase(format);
        MediaType contentType = csv
                ? new MediaType("text", "csv", StandardCharsets.UTF_8)
                : MediaType.APPLICATION_JSON;
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(contentType);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename("medroute-" + safeFilename(simRunId) + (csv ? ".csv" : ".json"))
                .build());
        return ResponseEntity.ok().headers(headers).body(content.getBytes(StandardCharsets.UTF_8));
    }

    private void broadcastAlerts(List<RerouteAlert> alerts) {
        alerts.forEach(alert -> liveWebSocketHandler.broadcast("reroute_alert", alert));
    }

    private PatientRequestDetails patientRequestDetails(CreateRequestBody body, CurrentUser caller) {
        if (caller == null) {
            String guestSessionId = requireGuestSessionId(body.guestSessionId());
            return new PatientRequestDetails(null, guestSessionId,
                    body.patientDisplayName(), body.patientContactPhone(),
                    body.patientBloodGroup(), body.patientGateNote());
        }
        if ("PATIENT".equals(caller.role())) {
            UserProfile profile = authService.getProfile(caller.id());
            return new PatientRequestDetails(caller.id(), null,
                    firstNonBlank(body.patientDisplayName(), profile.fullName()),
                    firstNonBlank(body.patientContactPhone(), profile.phone()),
                    firstNonBlank(body.patientBloodGroup(), profile.bloodGroup()),
                    body.patientGateNote());
        }
        if ("CONTROL_ROOM".equals(caller.role())) {
            return null;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only patients may create patient dispatches.");
    }

    private CurrentUser requireCaller(Authentication authentication) {
        CurrentUser caller = CurrentUser.from(authentication);
        if (caller == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in is required.");
        }
        return caller;
    }

    private Integer hospitalScope(CurrentUser caller) {
        if ("CONTROL_ROOM".equals(caller.role())) return null;
        if (!"HOSPITAL_DESK".equals(caller.role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Hospital Desk access is required.");
        }
        if (caller.hospitalId() != null) return caller.hospitalId();
        if (caller.demo()) return null;
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This staff account is not scoped to a hospital.");
    }

    private void requireHospitalRequestScope(long requestId, CurrentUser caller) {
        Integer hospitalId = hospitalScope(caller);
        if (hospitalId == null) return;
        Integer requestHospitalId = jdbcTemplate.query(
                "SELECT hospital_id FROM dispatch_requests WHERE id = ?",
                resultSet -> resultSet.next() ? nullableInteger(resultSet, "hospital_id") : null,
                requestId);
        if (!hospitalId.equals(requestHospitalId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Dispatch request was not found.");
        }
    }

    private void requireOwnerOrStaff(long requestId, Authentication authentication, String guestSessionId) {
        CurrentUser caller = CurrentUser.from(authentication);
        if (caller != null && ("HOSPITAL_DESK".equals(caller.role())
                || "CONTROL_ROOM".equals(caller.role()))) {
            requireHospitalRequestScope(requestId, caller);
            return;
        }
        if ("PATIENT".equals(caller == null ? null : caller.role())) {
            requirePatientOwner(requestId, caller, null);
            return;
        }
        if (caller == null) {
            requirePatientOwner(requestId, null, requireGuestSessionId(guestSessionId));
            return;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This account cannot access patient dispatches.");
    }

    private void requirePatientOwner(long requestId, CurrentUser caller, String guestSessionId) {
        Map<String, Object> owner = simulationService.getDispatchOwner(requestId);
        if (owner.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Dispatch request was not found.");
        }
        Object rawUserId = owner.get("patientUserId");
        Object rawGuestId = owner.get("guestSessionId");
        boolean matches = caller != null && "PATIENT".equals(caller.role())
                && rawUserId instanceof Number userId && userId.longValue() == caller.id();
        matches |= caller == null && guestSessionId != null && guestSessionId.equals(rawGuestId);
        if (!matches) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Dispatch request was not found.");
        }
    }

    private static String requireGuestSessionId(String guestSessionId) {
        if (guestSessionId == null || guestSessionId.isBlank() || guestSessionId.length() > 80) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "A valid guest session is required for this request.");
        }
        return guestSessionId;
    }

    private static String firstNonBlank(String preferred, String fallback) {
        return preferred == null || preferred.isBlank() ? fallback : preferred.trim();
    }

    private void requireKnownEntity(String sql, int id, String label) {
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class, id);
        if (count == null || count == 0) {
            throw new NoSuchElementException(label + " " + id + " was not found");
        }
    }

    private static String safeFilename(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static Integer nullableInteger(java.sql.ResultSet resultSet, String column)
            throws java.sql.SQLException {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }

    public record CreateRequestBody(
            @NotNull Enums.RequestType requestType,
            @NotNull Enums.PriorityTier priorityTier,
            @NotNull @Positive Integer originJunctionId,
            Integer destFacilityId,
            String reqAmbType,
            String reqBedType,
            String reqItemCode,
            Boolean coldChainRequired,
            Enums.EngineMode engineMode,
            Boolean hospitalDeskFlow,
            String clientSessionId,
            Double patientLat,
            Double patientLng,
            Double accuracyMeters,
            HospitalDestinationBody hospital,
            @Size(max = 80) String guestSessionId,
            @Size(max = 160) String patientDisplayName,
            @Size(max = 40) String patientContactPhone,
            @Size(max = 20) String patientBloodGroup,
            @Size(max = 200) String patientGateNote) {
    }

    public record HospitalDestinationBody(
            @Size(max = 100) String placeId,
            @Size(max = 24) String source,
            @NotBlank @Size(max = 180) String name,
            @Size(max = 40) String phone,
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            @PositiveOrZero Double distanceKm,
            @PositiveOrZero Integer etaSeconds,
            List<List<Double>> routeCoords) {
    }

    public record HospitalAssignmentBody(
            @Positive Integer ambulanceId,
            String vehicleNumber,
            String ambulanceType,
            String driverName,
            String driverPhone,
            String nurseName) {
    }

    public record HospitalStatusBody(@NotNull String status) {
    }

    public record HospitalVehicleTelemetryBody(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double latitude,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double longitude,
            @NotNull @DecimalMin("0.0") @DecimalMax("250.0") Double speedKmh,
            Boolean routeComplete) {
    }

    public record CancelDispatchBody(@Size(max = 120) String reason) {
    }

    public record HospitalPaymentBody(@NotBlank String status) {
    }

    public record SimulationSpeedBody(@NotNull Integer multiplier) {
    }

    public record PatientDetailsBody(
            @Size(max = 160) String patientDisplayName,
            @Size(max = 40) String patientContactPhone,
            @Size(max = 200) String patientGateNote) {
    }

    public record RoadUpdateBody(Boolean isBlocked, @DecimalMin("1.0") Double trafficMultiplier) {
    }

    public record CapacityUpdateBody(
            @PositiveOrZero Integer icuBeds,
            @PositiveOrZero Integer generalBeds,
            boolean markStale) {
    }

    public record UnitStatusBody(@NotNull Enums.UnitStatus status) {
    }

    public record SimulationControlBody(
            @NotNull String action,
            Integer speed,
            Boolean rushHour,
            Enums.EngineMode engineMode) {
    }
}
