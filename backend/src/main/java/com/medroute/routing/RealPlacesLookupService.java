package com.medroute.routing;

import com.medroute.model.Enums;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

@Service
public class RealPlacesLookupService {
    private static final System.Logger LOGGER =
            System.getLogger(RealPlacesLookupService.class.getName());
    private static final String ENDPOINT = "https://overpass-api.de/api/interpreter";
    private static final String USER_AGENT =
            "MedRoute/1.0 (server-side nearby emergency care lookup)";
    private static final int[] SEARCH_RADII_METERS = {5_000, 15_000, 35_000, 75_000};
    private static final long CACHE_TTL_MILLIS = 45 * 60_000L;
    private static final long EMPTY_CACHE_TTL_MILLIS = 60_000L;
    private static final long RATE_LIMIT_COOLDOWN_MILLIS = 90_000L;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<List<RealPlace>>> inFlight = new ConcurrentHashMap<>();
    private volatile long cooldownUntilMillis;

    public RealPlacesLookupService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    public List<RealPlace> findNearby(double lat, double lng, String mode) {
        if (!Double.isFinite(lat) || lat < -90 || lat > 90
                || !Double.isFinite(lng) || lng < -180 || lng > 180) {
            throw new IllegalArgumentException("Latitude or longitude is out of range");
        }
        boolean emergency = "emergency".equalsIgnoreCase(mode);
        if (!emergency && !"non_emergency".equalsIgnoreCase(mode)) {
            throw new IllegalArgumentException("Mode must be 'emergency' or 'non_emergency'");
        }
        double lookupLat = Math.round(lat * 100.0) / 100.0;
        double lookupLng = Math.round(lng * 100.0) / 100.0;
        String key = String.format(Locale.ROOT, "%.2f,%.2f:%s", lookupLat, lookupLng, emergency);
        long now = System.currentTimeMillis();
        CacheEntry cached = cache.get(key);
        if (cached != null && cached.expiresAtMillis() > now) return cached.places();

        CompletableFuture<List<RealPlace>> pending = new CompletableFuture<>();
        CompletableFuture<List<RealPlace>> existing = inFlight.putIfAbsent(key, pending);
        if (existing != null) {
            try {
                return existing.get();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return List.of();
            } catch (ExecutionException exception) {
                return List.of();
            }
        }

        try {
            return lookupAndCache(lat, lng, lookupLat, lookupLng, emergency, key);
        } catch (RuntimeException exception) {
            pending.complete(List.of());
            throw exception;
        } finally {
            inFlight.remove(key, pending);
        }
    }

    private List<RealPlace> lookupAndCache(double lat, double lng, double lookupLat, double lookupLng,
            boolean emergency, String key) {
        CompletableFuture<List<RealPlace>> pending = inFlight.get(key);
        List<RealPlace> places = List.of();
        if (System.currentTimeMillis() < cooldownUntilMillis) {
            cache.put(key, new CacheEntry(List.of(), cooldownUntilMillis));
            if (pending != null) pending.complete(List.of());
            return List.of();
        }
        for (int radiusMeters : SEARCH_RADII_METERS) {
            try {
                places = parseResponse(fetch(lookupLat, lookupLng, radiusMeters), radiusMeters / 1000);
                int relevantCount = (int) places.stream()
                        .filter(place -> emergency
                                ? place.facilityType() == Enums.FacilityType.HOSPITAL
                                : place.facilityType() != Enums.FacilityType.HOSPITAL)
                        .count();
                if (relevantCount >= (emergency ? 3 : 6)) {
                    break;
                }
                // A larger radius is useful only after a successful, valid empty response.
                if (radiusMeters == SEARCH_RADII_METERS[SEARCH_RADII_METERS.length - 1]) break;
            } catch (IOException exception) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Overpass nearby lookup failed at radius {0} km: {1}",
                        radiusMeters / 1000, exception.getMessage());
                break;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                LOGGER.log(System.Logger.Level.WARNING, "Overpass nearby lookup was interrupted");
                break;
            }
        }
        List<RealPlace> filtered = places.stream()
                .filter(place -> emergency
                        ? place.facilityType() == Enums.FacilityType.HOSPITAL
                        : place.facilityType() != Enums.FacilityType.HOSPITAL)
                .sorted(Comparator.comparingDouble(place -> distanceKm(lat, lng, place.lat(), place.lng())))
                .limit(25)
                .toList();
        if (filtered.isEmpty()) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "Overpass returned no {0} facilities near {1},{2}; caller may use region-bounded stored facilities",
                    emergency ? "emergency" : "non-emergency", lat, lng);
        }
        cache.put(key, new CacheEntry(filtered, System.currentTimeMillis()
                + (filtered.isEmpty() ? EMPTY_CACHE_TTL_MILLIS : CACHE_TTL_MILLIS)));
        if (pending != null) pending.complete(filtered);
        return filtered;
    }

    List<RealPlace> parseResponse(String json, int radiusKm) throws IOException {
        Map<String, Object> root = objectMapper.readValue(json, MAP_TYPE);
        Object rawElements = root.get("elements");
        if (!(rawElements instanceof List<?> elements)) return List.of();
        Map<String, RealPlace> places = new LinkedHashMap<>();
        for (Object rawElement : elements) {
            if (!(rawElement instanceof Map<?, ?> element)) continue;
            Object rawTags = element.get("tags");
            if (!(rawTags instanceof Map<?, ?> tags)) continue;
            Enums.FacilityType facilityType = facilityType(tags);
            if (facilityType == null) continue;
            double placeLat = coordinate(element.get("lat"), nestedCoordinate(element, "center", "lat"));
            double placeLng = coordinate(element.get("lon"), nestedCoordinate(element, "center", "lon"));
            Object rawId = element.get("id");
            Object rawType = element.get("type");
            if (!Double.isFinite(placeLat) || !Double.isFinite(placeLng)
                    || !(rawId instanceof Number id) || !(rawType instanceof String type)) continue;

            String name = string(tags.get("name"));
            if (name.isBlank()) name = "Unnamed care facility";
            String phone = firstNonBlank(string(tags.get("phone")), string(tags.get("contact:phone")));
            String street = String.join(" ", List.of(
                            string(tags.get("addr:housenumber")), string(tags.get("addr:street")))
                    .stream().filter(value -> !value.isBlank()).toList());
            String address = String.join(", ", List.of(
                            street, string(tags.get("addr:suburb")), string(tags.get("addr:city")))
                    .stream().filter(value -> !value.isBlank()).toList());
            String placeId = type + "/" + id.longValue();
            places.put(placeId, new RealPlace(
                    placeId,
                    name,
                    facilityType,
                    placeLat,
                    placeLng,
                    phone.isBlank() ? null : phone,
                    address,
                    radiusKm,
                    capabilityTier(facilityType, tags),
                    "OVERPASS"));
        }
        return List.copyOf(places.values());
    }

    private String fetch(double lat, double lng, int radiusMeters)
            throws IOException, InterruptedException {
        String query = "[out:json][timeout:5];(" +
                "nwr(around:" + radiusMeters + "," + lat + "," + lng + ")" +
                "[\"amenity\"~\"^(hospital|clinic|pharmacy|blood_bank)$\"];" +
                "nwr(around:" + radiusMeters + "," + lat + "," + lng + ")" +
                "[\"healthcare\"~\"^(hospital|clinic|health_centre|doctors|pharmacy|blood_bank)$\"];" +
                ");out center tags;";
        HttpRequest request = HttpRequest.newBuilder(URI.create(ENDPOINT))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "data=" + URLEncoder.encode(query, StandardCharsets.UTF_8)))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            if (response.statusCode() == 429) cooldownUntilMillis = System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MILLIS;
            throw new IOException("Overpass returned HTTP " + response.statusCode());
        }
        LOGGER.log(System.Logger.Level.INFO,
                "Overpass nearby lookup source=OVERPASS radius={0}km",
                radiusMeters / 1000);
        return response.body();
    }

    private static Enums.FacilityType facilityType(Map<?, ?> tags) {
        String amenity = string(tags.get("amenity"));
        String healthcare = string(tags.get("healthcare"));
        String value = amenity.isBlank() ? healthcare : amenity;
        return switch (value) {
            case "hospital" -> Enums.FacilityType.HOSPITAL;
            case "clinic", "doctors", "health_centre" -> Enums.FacilityType.CLINIC;
            case "pharmacy" -> Enums.FacilityType.PHARMACY;
            case "blood_bank" -> Enums.FacilityType.BLOOD_BANK;
            default -> null;
        };
    }

    private static String capabilityTier(Enums.FacilityType type, Map<?, ?> tags) {
        String specialty = string(tags.get("healthcare:speciality")).toLowerCase(Locale.ROOT);
        String emergencyTag = string(tags.get("emergency"));
        boolean emergency = (!emergencyTag.isBlank() && !"no".equalsIgnoreCase(emergencyTag))
                || specialty.contains("emergency");
        if (type == Enums.FacilityType.HOSPITAL && specialty.contains("trauma")) return "TRAUMA_ER";
        if (type == Enums.FacilityType.HOSPITAL && specialty.contains("intensive")) return "ICU_HOSPITAL";
        if (type == Enums.FacilityType.HOSPITAL && emergency) return "HOSPITAL_ER";
        if (type == Enums.FacilityType.HOSPITAL) return "HOSPITAL";
        return "HEALTH_CENTRE";
    }

    private static double coordinate(Object direct, Object centered) {
        Object value = direct instanceof Number ? direct : centered;
        return value instanceof Number number ? number.doubleValue() : Double.NaN;
    }

    private static Object nestedCoordinate(Map<?, ?> map, String parent, String child) {
        Object value = map.get(parent);
        return value instanceof Map<?, ?> nested ? nested.get(child) : null;
    }

    private static String string(Object value) {
        return value instanceof String text ? text.trim() : "";
    }

    private static String firstNonBlank(String first, String second) {
        return first.isBlank() ? second : first;
    }

    private static double distanceKm(double lat1, double lng1, double lat2, double lng2) {
        double latDelta = Math.toRadians(lat2 - lat1);
        double lngDelta = Math.toRadians(lng2 - lng1);
        double a = Math.sin(latDelta / 2) * Math.sin(latDelta / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(lngDelta / 2) * Math.sin(lngDelta / 2);
        return 6371.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private record CacheEntry(List<RealPlace> places, long expiresAtMillis) {
    }
}
