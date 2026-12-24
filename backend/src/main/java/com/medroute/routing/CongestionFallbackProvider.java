package com.medroute.routing;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

@Component
public class CongestionFallbackProvider {
    private static final System.Logger LOGGER =
            System.getLogger(CongestionFallbackProvider.class.getName());
    private static final ZoneId INDIA_ZONE = ZoneId.of("Asia/Kolkata");
    private static final double EARTH_RADIUS_METERS = 6_371_000.0;
    private final RoadGeometryProvider roadGeometryProvider;
    private final Clock clock;
    private final double ambulanceSpeedFactor;

    @Autowired
    public CongestionFallbackProvider(
            RoadGeometryProvider roadGeometryProvider,
            @Value("${app.ambulance-speed-factor:1.0}") double ambulanceSpeedFactor) {
        this(roadGeometryProvider, Clock.system(INDIA_ZONE), ambulanceSpeedFactor);
    }

    CongestionFallbackProvider(
            RoadGeometryProvider roadGeometryProvider, Clock clock, double ambulanceSpeedFactor) {
        if (ambulanceSpeedFactor < 0.9 || ambulanceSpeedFactor > 1.0) {
            throw new IllegalArgumentException("Ambulance speed factor must be between 0.90 and 1.00");
        }
        this.roadGeometryProvider = roadGeometryProvider;
        this.clock = clock;
        this.ambulanceSpeedFactor = ambulanceSpeedFactor;
    }

    public TrafficRoute route(
            double originLat, double originLng, double destinationLat, double destinationLng) {
        RoadGeometryProvider.RoadGeometry geometry;
        try {
            geometry = roadGeometryProvider.route(originLat, originLng, destinationLat, destinationLng);
        } catch (IOException exception) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "OSRM road lookup failed; using straight-line fallback: {0}", exception.getMessage());
            geometry = straightLineGeometry(originLat, originLng, destinationLat, destinationLng);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            LOGGER.log(System.Logger.Level.WARNING,
                    "OSRM road lookup interrupted; using straight-line fallback");
            geometry = straightLineGeometry(originLat, originLng, destinationLat, destinationLng);
        }

        double distanceMeters = geometry.distanceMeters();
        double distanceKm = distanceMeters / 1000.0;
        boolean metro = isMetroArea(originLat, originLng) || isMetroArea(destinationLat, destinationLng);
        double effectiveSpeed = speedFor(clock.instant().atZone(INDIA_ZONE), metro) * ambulanceSpeedFactor;
        int noTrafficSeconds = (int) Math.ceil(distanceKm / 45.0 * 3600.0);
        int liveSeconds = (int) Math.ceil(distanceKm / effectiveSpeed * 3600.0);
        int delaySeconds = Math.max(0, liveSeconds - noTrafficSeconds);
        String level = TomTomTrafficProvider.trafficLevel(delaySeconds, noTrafficSeconds);
        List<TrafficRoute.TrafficSegment> segments = syntheticSegments(
                geometry.routeCoords(), effectiveSpeed, delaySeconds, level);
        return new TrafficRoute(geometry.routeCoords(), (int) Math.ceil(distanceMeters),
                liveSeconds, noTrafficSeconds, liveSeconds, delaySeconds, level,
                "ESTIMATED_IST_PROFILE", segments);
    }

    static double speedFor(ZonedDateTime time, boolean metro) {
        LocalTime localTime = time.toLocalTime();
        DayOfWeek day = time.getDayOfWeek();
        boolean weekdayRush = day != DayOfWeek.SUNDAY
                && (between(localTime, LocalTime.of(8, 30), LocalTime.of(11, 30))
                || between(localTime, LocalTime.of(17, 30), LocalTime.of(21, 30)));
        boolean night = !localTime.isBefore(LocalTime.of(22, 30))
                || localTime.isBefore(LocalTime.of(6, 30));
        boolean daytime = !localTime.isBefore(LocalTime.of(11, 30))
                && localTime.isBefore(LocalTime.of(17, 30));
        if (weekdayRush) return metro ? 15.0 : 25.0;
        if (night) return metro ? 37.0 : 39.0;
        if (daytime) return metro ? 21.0 : 36.0;
        return metro ? 29.0 : 33.0;
    }

    static boolean isMetroArea(double lat, double lng) {
        return inside(lat, lng, 12.75, 13.15, 77.35, 77.85) // Bengaluru
                || inside(lat, lng, 18.85, 19.30, 72.75, 73.10) // Mumbai
                || inside(lat, lng, 18.35, 18.70, 73.70, 74.00) // Pune
                || inside(lat, lng, 22.40, 22.70, 88.20, 88.50) // Kolkata
                || inside(lat, lng, 28.30, 28.90, 76.80, 77.50) // Delhi-NCR
                || inside(lat, lng, 17.20, 17.60, 78.20, 78.70) // Hyderabad
                || inside(lat, lng, 12.80, 13.30, 80.00, 80.40); // Chennai
    }

    private static List<TrafficRoute.TrafficSegment> syntheticSegments(
            List<List<Double>> coords, double speedKmh, int delay, String level) {
        if (coords.size() < 2) return List.of();
        int segmentCount = Math.min(3, coords.size() - 1);
        List<TrafficRoute.TrafficSegment> segments = new ArrayList<>(segmentCount);
        int magnitude = switch (level) {
            case "SEVERE" -> 3;
            case "HEAVY" -> 2;
            case "MODERATE" -> 1;
            default -> 0;
        };
        int start = 0;
        for (int index = 0; index < segmentCount; index++) {
            int end = (int) Math.round((double) (index + 1) * (coords.size() - 1) / segmentCount);
            int segmentDelay = (int) Math.round((double) delay / segmentCount);
            segments.add(new TrafficRoute.TrafficSegment(
                    start, end, level, magnitude, speedKmh, segmentDelay));
            start = end;
        }
        return List.copyOf(segments);
    }

    private static RoadGeometryProvider.RoadGeometry straightLineGeometry(
            double originLat, double originLng, double destinationLat, double destinationLng) {
        double distanceMeters = haversineMeters(originLat, originLng, destinationLat, destinationLng) * 1.32;
        return new RoadGeometryProvider.RoadGeometry(distanceMeters, List.of(
                List.of(originLat, originLng), List.of(destinationLat, destinationLng)));
    }

    private static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double firstLat = Math.toRadians(lat1);
        double secondLat = Math.toRadians(lat2);
        double deltaLat = secondLat - firstLat;
        double deltaLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(deltaLat / 2) * Math.sin(deltaLat / 2)
                + Math.cos(firstLat) * Math.cos(secondLat)
                * Math.sin(deltaLng / 2) * Math.sin(deltaLng / 2);
        return EARTH_RADIUS_METERS * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static boolean inside(
            double lat, double lng, double minLat, double maxLat, double minLng, double maxLng) {
        return lat >= minLat && lat <= maxLat && lng >= minLng && lng <= maxLng;
    }

    private static boolean between(LocalTime time, LocalTime start, LocalTime end) {
        return !time.isBefore(start) && time.isBefore(end);
    }
}
