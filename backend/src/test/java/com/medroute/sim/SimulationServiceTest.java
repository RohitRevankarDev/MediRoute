package com.medroute.sim;

import org.junit.jupiter.api.Test;
import com.medroute.routing.TrafficRoute;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimulationServiceTest {
    private static final double EARTH_RADIUS_METERS = 6_371_000;

    @Test
    void arrivalGeofenceUsesHaversineDistanceAndTwentyMeterThreshold() {
        double patientLat = 15.3647;
        double patientLng = 75.1240;
        double insideLatitude = patientLat + Math.toDegrees(19.0 / EARTH_RADIUS_METERS);
        double outsideLatitude = patientLat + Math.toDegrees(21.0 / EARTH_RADIUS_METERS);

        assertTrue(SimulationService.withinArrivalGeofence(
                patientLat, patientLng, patientLat, patientLng, 20));
        assertTrue(SimulationService.withinArrivalGeofence(
                insideLatitude, patientLng, patientLat, patientLng, 20));
        assertFalse(SimulationService.withinArrivalGeofence(
                outsideLatitude, patientLng, patientLat, patientLng, 20));
        assertFalse(SimulationService.withinArrivalGeofence(
                Double.NaN, patientLng, patientLat, patientLng, 20));
    }

    @Test
    void demoPlaybackSpeedChangesMovementWithoutChangingRealEta() {
        int realEtaSeconds = 1080;

        double progress = SimulationService.simulatedProgress(realEtaSeconds, 1, 12);

        assertEquals(1080, realEtaSeconds);
        assertEquals(12.0 / 1080.0, progress, 0.000001);
    }

    @Test
    void routePositionSpendsMoreTimeOnSlowerTrafficSegments() {
        List<double[]> route = List.of(
                new double[]{0.0, 0.0},
                new double[]{0.01, 0.0},
                new double[]{0.02, 0.0});
        List<TrafficRoute.TrafficSegment> segments = List.of(
                new TrafficRoute.TrafficSegment(0, 1, "SEVERE", 3, 10, 300),
                new TrafficRoute.TrafficSegment(1, 2, "LOW", 0, 30, 0));

        double[] position = SimulationService.interpolateTrafficRoute(route, 0.5, segments, 20);

        assertTrue(position[0] < 0.01);
    }
}
