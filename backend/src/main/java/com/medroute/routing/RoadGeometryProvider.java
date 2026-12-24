package com.medroute.routing;

import java.io.IOException;
import java.util.List;

@FunctionalInterface
public interface RoadGeometryProvider {
    RoadGeometry route(double originLat, double originLng, double destinationLat, double destinationLng)
            throws IOException, InterruptedException;

    record RoadGeometry(double distanceMeters, List<List<Double>> routeCoords) {
        public RoadGeometry {
            routeCoords = routeCoords.stream().map(List::copyOf).toList();
        }
    }
}
