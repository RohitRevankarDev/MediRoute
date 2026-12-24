package com.medroute.routing;

import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class TrafficRoutingService {
    private static final System.Logger LOGGER =
            System.getLogger(TrafficRoutingService.class.getName());
    private static final long CACHE_TTL_MILLIS = 120_000;
    private static final int MAX_CACHE_SIZE = 1_000;
    private final TomTomTrafficProvider tomTomTrafficProvider;
    private final CongestionFallbackProvider fallbackProvider;
    private final Map<CoordinateKey, CacheEntry> cache = new ConcurrentHashMap<>();

    public TrafficRoutingService(
            TomTomTrafficProvider tomTomTrafficProvider,
            CongestionFallbackProvider fallbackProvider) {
        this.tomTomTrafficProvider = tomTomTrafficProvider;
        this.fallbackProvider = fallbackProvider;
    }

    public TrafficRoute route(
            double originLat, double originLng, double destinationLat, double destinationLng) {
        validateCoordinate(originLat, originLng);
        validateCoordinate(destinationLat, destinationLng);
        CoordinateKey key = new CoordinateKey(
                grid(originLat), grid(originLng), grid(destinationLat), grid(destinationLng));
        long now = System.currentTimeMillis();
        CacheEntry cached = cache.get(key);
        if (cached != null && cached.expiresAtMillis() > now) return cached.route();

        TrafficRoute route = cache.compute(key, (ignored, current) -> {
            long computeTime = System.currentTimeMillis();
            if (current != null && current.expiresAtMillis() > computeTime) return current;
            TrafficRoute result = calculate(originLat, originLng, destinationLat, destinationLng);
            return new CacheEntry(result, computeTime + CACHE_TTL_MILLIS);
        }).route();
        if (cache.size() > MAX_CACHE_SIZE) {
            cache.entrySet().removeIf(entry -> entry.getValue().expiresAtMillis() <= now);
            if (cache.size() > MAX_CACHE_SIZE) {
                cache.keySet().stream().limit(cache.size() - MAX_CACHE_SIZE).forEach(cache::remove);
            }
        }
        return route;
    }

    public Map<String, Object> status() {
        return Map.of(
                "trafficSource", tomTomTrafficProvider.isConfigured()
                        ? "TOMTOM_LIVE" : "ESTIMATED_IST_PROFILE",
                "liveTrafficEnabled", tomTomTrafficProvider.isConfigured(),
                "trafficTilesEnabled", tomTomTrafficProvider.areTrafficTilesEnabled());
    }

    public Optional<byte[]> trafficTile(int z, int x, int y) {
        try {
            return tomTomTrafficProvider.trafficTile(z, x, y);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            LOGGER.log(System.Logger.Level.WARNING,
                    "TomTom Orbis traffic tile lookup interrupted; returning no tile");
            return Optional.empty();
        } catch (java.io.IOException exception) {
            LOGGER.log(System.Logger.Level.WARNING,
                    "TomTom Orbis traffic tile lookup failed; returning no tile: {0}",
                    exception.getMessage());
            return Optional.empty();
        }
    }

    private TrafficRoute calculate(
            double originLat, double originLng, double destinationLat, double destinationLng) {
        if (tomTomTrafficProvider.isConfigured()) {
            try {
                return tomTomTrafficProvider.route(originLat, originLng, destinationLat, destinationLng);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                LOGGER.log(System.Logger.Level.WARNING,
                        "TomTom traffic lookup interrupted; using estimated IST traffic");
            } catch (java.io.IOException | RuntimeException exception) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "TomTom traffic lookup failed; using estimated IST traffic: {0}",
                        exception.getMessage());
            }
        }
        return fallbackProvider.route(originLat, originLng, destinationLat, destinationLng);
    }

    private static long grid(double coordinate) {
        return Math.round(coordinate / 0.002);
    }

    private static void validateCoordinate(double lat, double lng) {
        if (!Double.isFinite(lat) || !Double.isFinite(lng)
                || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
            throw new IllegalArgumentException("Route coordinates are invalid");
        }
    }

    private record CoordinateKey(long originLat, long originLng, long destinationLat, long destinationLng) {
    }

    private record CacheEntry(TrafficRoute route, long expiresAtMillis) {
    }
}
