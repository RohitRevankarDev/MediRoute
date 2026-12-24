package com.medroute.routing;

import java.util.List;

public record TrafficRoute(
        List<List<Double>> routeCoords,
        int distanceMeters,
        int liveDurationSeconds,
        int noTrafficDurationSeconds,
        Integer historicDurationSeconds,
        int trafficDelaySeconds,
        String trafficLevel,
        String trafficSource,
        List<TrafficSegment> trafficSegments) {
    public TrafficRoute {
        routeCoords = routeCoords.stream().map(List::copyOf).toList();
        trafficSegments = List.copyOf(trafficSegments);
    }

    public record TrafficSegment(
            int startIdx,
            int endIdx,
            String category,
            int magnitude,
            double speedKmh,
            int delaySeconds) {
    }
}
