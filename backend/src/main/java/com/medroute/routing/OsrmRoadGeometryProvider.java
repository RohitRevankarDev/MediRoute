package com.medroute.routing;

import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class OsrmRoadGeometryProvider implements RoadGeometryProvider {
    private static final String USER_AGENT =
            "MedRoute/1.0 (server-side emergency dispatch routing; OSRM road geometry)";
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();
    private final ObjectMapper objectMapper;

    public OsrmRoadGeometryProvider(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public RoadGeometry route(double originLat, double originLng, double destinationLat, double destinationLng)
            throws IOException, InterruptedException {
        String url = String.format(Locale.ROOT,
                "https://router.project-osrm.org/route/v1/driving/%.6f,%.6f;%.6f,%.6f"
                        + "?overview=full&geometries=geojson",
                originLng, originLat, destinationLng, destinationLat);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("OSRM returned HTTP " + response.statusCode());
        }
        Map<String, Object> root = objectMapper.readValue(
                response.body(), new TypeReference<>() {
                });
        List<Map<String, Object>> routes = mapList(root.get("routes"));
        if (!"Ok".equals(root.get("code")) || routes.isEmpty()) {
            throw new IOException("OSRM did not return a drivable route");
        }
        Map<String, Object> route = routes.getFirst();
        double distanceMeters = route.get("distance") instanceof Number distance ? distance.doubleValue() : 0.0;
        Map<String, Object> geometry = asMap(route.get("geometry"));
        List<List<Double>> coordinates = new ArrayList<>();
        for (Object rawPoint : list(geometry.get("coordinates"))) {
            List<?> point = rawPoint instanceof List<?> values ? values : List.of();
            if (point.size() < 2 || !(point.get(0) instanceof Number lng)
                    || !(point.get(1) instanceof Number lat)) continue;
            coordinates.add(List.of(lat.doubleValue(), lng.doubleValue()));
        }
        if (distanceMeters <= 0 || coordinates.size() < 2) {
            throw new IOException("OSRM route geometry was incomplete");
        }
        return new RoadGeometry(distanceMeters, coordinates);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> mapList(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        return list.stream().filter(Map.class::isInstance)
                .map(item -> (Map<String, Object>) item).toList();
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }
}
