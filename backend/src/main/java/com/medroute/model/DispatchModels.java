package com.medroute.model;

import java.util.List;

public final class DispatchModels {
    private DispatchModels() {
    }

    public record TurnInstruction(
            String maneuver,
            int junctionId,
            String junctionName,
            double distanceMeters,
            String instructionText) {
    }

    public record RouteResult(
            boolean reachable,
            Enums.EngineMode engineMode,
            List<Integer> nodeIds,
            List<Integer> edgeIds,
            List<double[]> polyline,
            double etaMins,
            double distanceKm,
            int nodesExplored,
            double computeMs,
            List<TurnInstruction> turns) {
    }

    public record CreateRequestCommand(
            String idempotencyKey,
            Enums.RequestType requestType,
            Enums.PriorityTier priorityTier,
            int originJunctionId,
            Integer destFacilityId,
            String reqAmbType,
            String reqBedType,
            String reqItemCode,
            boolean coldChainRequired,
            Enums.EngineMode engineMode,
            String simRunId,
            double simClockMin) {
    }

    public record HospitalAssignment(
            Integer ambulanceId,
            String vehicleNumber,
            String ambulanceType,
            String driverName,
            String driverPhone,
            String nurseName) {
    }

    public record PatientRequestDetails(
            Long patientUserId,
            String guestSessionId,
            String patientDisplayName,
            String patientContactPhone,
            String patientBloodGroup,
            String patientGateNote) {
    }

    public record HospitalDestination(
            String placeId,
            String source,
            String name,
            String phone,
            double lat,
            double lng,
            double distanceKm,
            int etaSeconds,
            List<List<Double>> routeCoords) {
    }

    public record DisqualifiedCandidate(int facilityId, String facilityName, double distanceKm, String reason) {
    }

    public record ExplainableScorecard(
            int unitId,
            String unitCallSign,
            Integer sourceFacilityId,
            Integer targetFacilityId,
            String targetFacilityName,
            double leg1Mins,
            double leg2Mins,
            double prepWaitMins,
            double herdPenaltyMins,
            double stalenessPenaltyMins,
            double totalScoreMins,
            Long linkedBloodRequestId,
            List<DisqualifiedCandidate> disqualified) {
    }

    public record DispatchOutcome(
            Long requestId,
            Long assignmentId,
            boolean duplicate,
            boolean assigned,
            Long preemptedRequestId,
            Long linkedBloodRequestId,
            String status,
            Integer unitId,
            Integer targetFacilityId,
            RouteResult leg1,
            RouteResult leg2,
            ExplainableScorecard scorecard,
            String message) {
    }

    public record RerouteAlert(
            long requestId,
            long assignmentId,
            int unitId,
            String unitCallSign,
            int blockedRoadId,
            String blockedRoadName,
            double oldEtaMins,
            double newEtaMins,
            List<double[]> oldPolyline,
            List<double[]> newPolyline,
            TurnInstruction nextTurn,
            boolean hospitalChanged,
            Integer newTargetFacilityId,
            String spokenMessage) {
    }

    public record NearbyFacilityItem(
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
            boolean isStale,
            RouteResult route) {
    }

    public record BatchPairPlan(
            long primaryRequestId,
            long secondaryRequestId,
            String batchGroupId,
            int sharedHubId,
            double combinedEtaMins,
            double detourRatio) {
    }

    public record RebalanceMove(
            int unitId,
            String callSign,
            String fromZone,
            String toZone,
            int targetJunctionId,
            RouteResult route) {
    }
}
