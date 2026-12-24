package com.medroute.routing;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrafficRoutingServiceTest {
    private static final ObjectMapper OBJECT_MAPPER = JsonMapper.builder().build();

    @Test
    void parsesOrbisV2TrafficSummaryGeometryAndTrafficSections() {
        String response = """
                {
                  "routes": [{
                    "summary": {
                      "lengthInMeters": 4200,
                      "travelTimeInSeconds": 1080,
                      "trafficDelayInSeconds": 740
                    },
                    "legs": [{
                      "points": [
                        {"latitude": 12.9716, "longitude": 77.5946},
                        {"latitude": 12.9750, "longitude": 77.5970},
                        {"latitude": 12.9800, "longitude": 77.6000}
                      ]
                    }],
                    "sections": [
                      {
                        "sectionType": "TRAFFIC",
                        "startPointIndex": 0,
                        "endPointIndex": 1,
                        "simpleCategory": "JAM",
                        "effectiveSpeedInKmh": 12.5,
                        "delayInSeconds": 740,
                        "magnitudeOfDelay": 3
                      },
                      {
                        "sectionType": "TRAFFIC",
                        "startPointIndex": 1,
                        "endPointIndex": 2,
                        "simpleCategory": "SLOW"
                      }
                    ]
                  }]
                }
                """;

        TrafficRoute route = TomTomTrafficProvider.parseResponse(response, OBJECT_MAPPER);

        assertEquals(4200, route.distanceMeters());
        assertEquals(1080, route.liveDurationSeconds());
        assertEquals(340, route.noTrafficDurationSeconds());
        assertNull(route.historicDurationSeconds());
        assertEquals(740, route.trafficDelaySeconds());
        assertEquals("SEVERE", route.trafficLevel());
        assertEquals("TOMTOM_LIVE", route.trafficSource());
        assertEquals(List.of(12.9716, 77.5946), route.routeCoords().getFirst());
        assertEquals("SEVERE", route.trafficSegments().getFirst().category());
        assertEquals(3, route.trafficSegments().getFirst().magnitude());
        assertEquals(2, route.trafficSegments().size());
        assertEquals(0.0, route.trafficSegments().getLast().speedKmh());
        assertEquals(0, route.trafficSegments().getLast().delaySeconds());
    }

    @Test
    void buildsOrbisV2RouteUrlWithOnlySupportedParameters() {
        URI uri = TomTomTrafficProvider.routeUri(
                15.3647, 75.1240, 15.3810, 75.1320, "test-key");

        assertEquals("https://api.tomtom.com/maps/orbis/routing/calculateRoute/" +
                        "15.364700,75.124000:15.381000,75.132000/json",
                uri.getScheme() + "://" + uri.getAuthority() + uri.getPath());
        assertEquals("apiVersion=2&key=test-key&routeType=fast&traffic=live&travelMode=car" +
                        "&departAt=now&sectionType=traffic",
                uri.getRawQuery());
        assertEquals("https://api.tomtom.com/maps/orbis/traffic/flow/raster/tile/5/12/7",
                TomTomTrafficProvider.tileUri(5, 12, 7, "test-key").toString()
                        .split("\\?")[0]);
    }

    @Test
    void defaultsMissingOrbisTrafficDelayAndKeepsTilesOptIn() throws Exception {
        String response = """
                {
                  "routes": [{
                    "summary": {"lengthInMeters": 900, "travelTimeInSeconds": 77},
                    "legs": [{"points": [
                      {"latitude": 15.3647, "longitude": 75.1240},
                      {"latitude": 15.3700, "longitude": 75.1280}
                    ]}]
                  }]
                }
                """;
        TrafficRoute route = TomTomTrafficProvider.parseResponse(response, OBJECT_MAPPER);
        TomTomTrafficProvider provider = new TomTomTrafficProvider("test-key", false, OBJECT_MAPPER);

        assertEquals(0, route.trafficDelaySeconds());
        assertEquals(77, route.noTrafficDurationSeconds());
        assertTrue(provider.trafficTile(0, 0, 0).isEmpty());
        assertFalse(provider.areTrafficTilesEnabled());
    }

    @Test
    void bengaluruPeakFallbackProducesCongestedRatherThanOpenRoadEta() {
        RoadGeometryProvider geometry = (originLat, originLng, destinationLat, destinationLng) ->
                new RoadGeometryProvider.RoadGeometry(4200, List.of(
                        List.of(12.9716, 77.5946), List.of(12.9800, 77.6000)));
        Clock morningPeakIst = Clock.fixed(Instant.parse("2026-12-24T04:00:00Z"), ZoneOffset.UTC);
        CongestionFallbackProvider fallback =
                new CongestionFallbackProvider(geometry, morningPeakIst, 1.0);

        TrafficRoute route = fallback.route(12.9716, 77.5946, 12.9800, 77.6000);
        double minutes = route.liveDurationSeconds() / 60.0;

        assertTrue(minutes >= 13 && minutes <= 22, "peak Bengaluru ETA was " + minutes + " minutes");
        assertEquals("ESTIMATED_IST_PROFILE", route.trafficSource());
        assertTrue(route.trafficDelaySeconds() > 0);
        assertEquals(3, route.trafficSegments().getFirst().magnitude());
    }

    @Test
    void roundedCoordinatesReuseTomTomResultWithinCacheTtl() throws Exception {
        TomTomTrafficProvider tomTom = mock(TomTomTrafficProvider.class);
        CongestionFallbackProvider fallback = mock(CongestionFallbackProvider.class);
        TrafficRoute route = new TrafficRoute(
                List.of(List.of(12.9716, 77.5946), List.of(12.9800, 77.6000)),
                4200, 1080, 340, 900, 740, "SEVERE", "TOMTOM_LIVE", List.of());
        when(tomTom.isConfigured()).thenReturn(true);
        when(tomTom.route(12.9716, 77.5946, 12.9800, 77.6000)).thenReturn(route);
        TrafficRoutingService service = new TrafficRoutingService(tomTom, fallback);

        service.route(12.9716, 77.5946, 12.9800, 77.6000);
        service.route(12.9717, 77.5947, 12.9801, 77.6001);

        verify(tomTom, times(1)).route(12.9716, 77.5946, 12.9800, 77.6000);
    }
}
