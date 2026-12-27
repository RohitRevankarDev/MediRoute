package com.medroute.routing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class TomTomTrafficProvider {
    private static final String ROUTING_ENDPOINT =
            "https://api.tomtom.com/maps/orbis/routing/calculateRoute/";
    private static final String TRAFFIC_TILE_ENDPOINT =
            "https://api.tomtom.com/maps/orbis/traffic/flow/raster/tile/";
    private static final String USER_AGENT =
            "MedRoute/1.0 (server-side emergency dispatch routing; traffic estimate client)";
    private final String apiKey;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean trafficTilesEnabled;

    public TomTomTrafficProvider(
            @Value("${traffic.tomtom-api-key:}") String apiKey,
            @Value("${traffic.tiles-enabled:false}") boolean trafficTilesEnabled,
            ObjectMapper objectMapper) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.objectMapper = objectMapper;
        this.trafficTilesEnabled = new AtomicBoolean(trafficTilesEnabled && !this.apiKey.isBlank());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public boolean isConfigured() {
        return !apiKey.isBlank();
    }

    public boolean areTrafficTilesEnabled() {
        return isConfigured() && trafficTilesEnabled.get();
    }

    public Optional<byte[]> trafficTile(int z, int x, int y) throws IOException, InterruptedException {
        if (!areTrafficTilesEnabled()) return Optional.empty();
        if (z < 0 || z > 22 || x < 0 || y < 0 || x >= (1L << z) || y >= (1L << z)) {
            throw new IllegalArgumentException("Traffic tile coordinates are invalid");
        }
        HttpRequest request = HttpRequest.newBuilder(tileUri(z, x, y, apiKey))
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "image/png")
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() == 204) return Optional.empty();
        if (response.statusCode() == 400 || response.statusCode() == 401
                || response.statusCode() == 403 || response.statusCode() == 404
                || response.statusCode() == 405 || response.statusCode() == 410
                || response.statusCode() == 422) {
            trafficTilesEnabled.set(false);
            System.getLogger(TomTomTrafficProvider.class.getName()).log(
                    System.Logger.Level.WARNING,
                    "TomTom Orbis traffic tiles returned HTTP {0}; disabling the optional tile layer",
                    response.statusCode());
            return Optional.empty();
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("TomTom traffic tile request returned HTTP " + response.statusCode());
        }
        return Optional.of(response.body());
    }

    public TrafficRoute route(
            double originLat, double originLng, double destinationLat, double destinationLng)
            throws IOException, InterruptedException {
        if (!isConfigured()) {
            throw new IllegalStateException("TomTom traffic is not configured");
        }
        HttpRequest request = HttpRequest.newBuilder(routeUri(
                        originLat, originLng, destinationLat, destinationLng, apiKey))
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "application/json")
                .header("TomTom-Api-Version", "2")
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429) {
            throw new IOException("TomTom traffic request was rate limited");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("TomTom traffic request returned HTTP " + response.statusCode());
        }
        return parseResponse(response.body(), objectMapper);
    }

    public static TrafficRoute parseResponse(String json, ObjectMapper objectMapper) {
        Map<String, Object> root = readMap(json, objectMapper);
        Map<String, Object> route = firstMap(root.get("routes"));
        Map<String, Object> summary = asMap(route.get("summary"));
        List<Map<String, Object>> legs = mapList(route.get("legs"));
        List<List<Double>> coordinates = legs.isEmpty()
                ? List.of() : parsePoints(legs.getFirst().get("points"));
        if (coordinates.size() < 2) {
            throw new IllegalArgumentException("TomTom route did not include route geometry");
        }

        int liveSeconds = number(summary.get("travelTimeInSeconds"), 0);
        int delaySeconds = Math.max(0, number(summary.get("trafficDelayInSeconds"), 0));
        int noTrafficSeconds = Math.max(0, liveSeconds - delaySeconds);
        Integer historicSeconds = null;
        List<TrafficRoute.TrafficSegment> segments = mapList(route.get("sections")).stream()
                .filter(section -> "TRAFFIC".equalsIgnoreCase(string(section.get("sectionType"))))
                .map(section -> new TrafficRoute.TrafficSegment(
                        number(section.get("startPointIndex"), 0),
                        number(section.get("endPointIndex"), 0),
                        normalizeCategory(string(section.get("simpleCategory"))),
                        number(section.get("magnitudeOfDelay"), 0),
                        decimal(section.get("effectiveSpeedInKmh"), 0.0),
                        number(section.get("delayInSeconds"), 0)))
                .toList();
        if (segments.isEmpty()) {
            segments = List.of(new TrafficRoute.TrafficSegment(
                    0, coordinates.size() - 1, trafficLevel(delaySeconds, noTrafficSeconds),
                    0, 0, delaySeconds));
        }
        return new TrafficRoute(
                coordinates,
                number(summary.get("lengthInMeters"), 0),
                liveSeconds,
                noTrafficSeconds,
                historicSeconds,
                delaySeconds,
                trafficLevel(delaySeconds, noTrafficSeconds),
                "TOMTOM_LIVE",
                segments);
    }

    static URI routeUri(
            double originLat,
            double originLng,
            double destinationLat,
            double destinationLng,
            String apiKey) {
        String locations = String.format(Locale.ROOT, "%.6f,%.6f:%.6f,%.6f",
                originLat, originLng, destinationLat, destinationLng);
        String query = "apiVersion=2&key="
                + URLEncoder.encode(apiKey, java.nio.charset.StandardCharsets.UTF_8)
                + "&routeType=fast&traffic=live&travelMode=car&departAt=now&sectionType=traffic";
        return URI.create(ROUTING_ENDPOINT + locations + "/json?" + query);
    }

    static URI tileUri(int z, int x, int y, String apiKey) {
        String query = "apiVersion=2&key="
                + URLEncoder.encode(apiKey, java.nio.charset.StandardCharsets.UTF_8);
        return URI.create(TRAFFIC_TILE_ENDPOINT + z + "/" + x + "/" + y + "?" + query);
    }

    static String trafficLevel(int delaySeconds, int noTrafficSeconds) {
        if (delaySeconds <= 0 || noTrafficSeconds <= 0) return "LOW";
        double ratio = (double) delaySeconds / noTrafficSeconds;
        if (ratio >= 1.25) return "SEVERE";
        if (ratio >= 0.5) return "HEAVY";
        if (ratio >= 0.15) return "MODERATE";
        return "LOW";
    }

    private static String normalizeCategory(String category) {
        if (category == null) return "LOW";
        return switch (category.toUpperCase(Locale.ROOT)) {
            case "JAM", "SEVERE" -> "SEVERE";
            case "HEAVY", "QUEUED" -> "HEAVY";
            case "MODERATE" -> "MODERATE";
            case "SLOW", "MILD" -> "MODERATE";
            default -> "LOW";
        };
    }

    private static List<List<Double>> parsePoints(Object rawPoints) {
        List<List<Double>> points = new ArrayList<>();
        for (Map<String, Object> point : mapList(rawPoints)) {
            Double lat = nullableDecimal(point.get("latitude"));
            Double lng = nullableDecimal(point.get("longitude"));
            if (lat != null && lng != null && Math.abs(lat) <= 90 && Math.abs(lng) <= 180) {
                points.add(List.of(lat, lng));
            }
        }
        return points;
    }

    private static Map<String, Object> readMap(String json, ObjectMapper objectMapper) {
        Map<String, Object> result = objectMapper.readValue(json, new TypeReference<>() {
        });
        if (result == null) throw new IllegalArgumentException("TomTom returned an empty route response");
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static Map<String, Object> firstMap(Object value) {
        List<Map<String, Object>> values = mapList(value);
        if (values.isEmpty()) throw new IllegalArgumentException("TomTom returned no routes");
        return values.getFirst();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mapList(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        return list.stream().filter(Map.class::isInstance)
                .map(item -> (Map<String, Object>) item).toList();
    }

    private static int number(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static double decimal(Object value, double fallback) {
        return value instanceof Number number ? number.doubleValue() : fallback;
    }

    private static Double nullableDecimal(Object value) {
        return value instanceof Number number ? number.doubleValue() : null;
    }

    private static String string(Object value) {
        return value instanceof String text ? text : null;
    }
}
