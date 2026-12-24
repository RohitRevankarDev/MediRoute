package com.medroute.data;

import com.medroute.model.CityGraphData;
import com.medroute.model.Enums;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class OsmExtractorCli {
    private static final double BBOX_SOUTH = 28.5900;
    private static final double BBOX_WEST = 77.1850;
    private static final double BBOX_NORTH = 28.6350;
    private static final double BBOX_EAST = 77.2400;
    private static final String OVERPASS_URL = "https://overpass-api.de/api/interpreter";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OsmExtractorCli() {
    }

    public static void main(String[] args) throws Exception {
        CityGraphData graph = List.of(args).contains("--fallback-synthetic")
                ? createSyntheticGraph()
                : extractOpenStreetMapGraph();
        validateReferences(graph);

        Path output = outputPath();
        Files.createDirectories(output.getParent());
        Files.writeString(output, MAPPER.writeValueAsString(graph));
        System.out.printf("Wrote %d junctions and %d roads to %s%n",
                graph.junctions().size(), graph.roads().size(), output.toAbsolutePath());
    }

    private static Path outputPath() {
        return Files.isDirectory(Path.of("backend"))
                ? Path.of("backend", "data", "city_graph.json")
                : Path.of("data", "city_graph.json");
    }

    private static CityGraphData extractOpenStreetMapGraph() throws Exception {
        String query = String.format(Locale.ROOT,
                "[out:json][timeout:60];(way[\"highway\"](%.5f,%.5f,%.5f,%.5f););out body;>;out skel qt;",
                BBOX_SOUTH, BBOX_WEST, BBOX_NORTH, BBOX_EAST);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(OVERPASS_URL))
                .timeout(Duration.ofSeconds(90))
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString("data=" + java.net.URLEncoder.encode(
                        query, java.nio.charset.StandardCharsets.UTF_8)))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Overpass API returned HTTP " + response.statusCode());
        }

        JsonNode elements = MAPPER.readTree(response.body()).path("elements");
        Map<Long, Coordinate> osmNodes = new HashMap<>();
        List<JsonNode> ways = new ArrayList<>();
        for (JsonNode element : elements) {
            if ("node".equals(element.path("type").asText())) {
                osmNodes.put(element.path("id").asLong(),
                        new Coordinate(element.path("lat").asDouble(), element.path("lon").asDouble()));
            } else if ("way".equals(element.path("type").asText())) {
                ways.add(element);
            }
        }

        Map<Long, Integer> junctionIds = new LinkedHashMap<>();
        List<CityGraphData.Junction> junctions = new ArrayList<>();
        for (JsonNode way : ways) {
            for (JsonNode ref : way.path("nodes")) {
                long osmId = ref.asLong();
                Coordinate coordinate = osmNodes.get(osmId);
                if (coordinate != null && !junctionIds.containsKey(osmId)) {
                    int id = junctionIds.size() + 1;
                    junctionIds.put(osmId, id);
                    junctions.add(new CityGraphData.Junction(id, "OSM Junction " + id,
                            zoneFor(coordinate.lat(), coordinate.lng()), coordinate.lat(), coordinate.lng()));
                }
            }
        }
        if (junctions.size() < 2) {
            throw new IOException("The OpenStreetMap query returned too few road junctions");
        }

        List<CityGraphData.Road> roads = new ArrayList<>();
        int roadId = 1;
        for (JsonNode way : ways) {
            JsonNode refs = way.path("nodes");
            JsonNode tags = way.path("tags");
            String roadName = tags.path("name").asText("Unnamed OSM road");
            String roadType = tags.path("highway").asText("road");
            String oneWay = tags.path("oneway").asText().toLowerCase();
            for (int index = 0; index + 1 < refs.size(); index++) {
                long fromOsmId = refs.get(index).asLong();
                long toOsmId = refs.get(index + 1).asLong();
                Coordinate from = osmNodes.get(fromOsmId);
                Coordinate to = osmNodes.get(toOsmId);
                Integer fromId = junctionIds.get(fromOsmId);
                Integer toId = junctionIds.get(toOsmId);
                if (from == null || to == null || fromId == null || toId == null || fromId.equals(toId)) {
                    continue;
                }
                if ("-1".equals(oneWay)) {
                    int reverseId = fromId;
                    fromId = toId;
                    toId = reverseId;
                    Coordinate reverseCoordinate = from;
                    from = to;
                    to = reverseCoordinate;
                }
                double distance = distanceKm(from, to);
                roadId = addRoadSegment(roads, junctions, roadId, fromId, toId,
                        roadName, roadType, distance, 1.0);
                if (!List.of("yes", "true", "1", "-1").contains(oneWay)) {
                    roadId = addRoadSegment(roads, junctions, roadId, toId, fromId,
                            roadName, roadType, distance, 1.0);
                }
            }
        }
        if (roads.isEmpty()) {
            throw new IOException("The OpenStreetMap query returned no usable road segments");
        }
        return addFacilitiesAndFleet(junctions, roads);
    }

    private static CityGraphData createSyntheticGraph() {
        List<CityGraphData.Junction> junctions = new ArrayList<>();
        for (int row = 0; row < 6; row++) {
            for (int column = 0; column < 7; column++) {
                int id = row * 7 + column + 1;
                double lat = BBOX_SOUTH + 0.004 + row * 0.0072;
                double lng = BBOX_WEST + 0.004 + column * 0.0075;
                junctions.add(new CityGraphData.Junction(id,
                        String.format("%s Junction %02d", zoneFor(lat, lng), id),
                        zoneFor(lat, lng), lat, lng));
            }
        }

        List<CityGraphData.Road> roads = new ArrayList<>();
        int roadId = 1;
        for (int row = 0; row < 6; row++) {
            for (int column = 0; column < 7; column++) {
                int fromId = row * 7 + column + 1;
                if (column > 0) {
                    roadId = addRoad(roads, junctions, roadId, fromId - 1, fromId, "District Connector");
                    roadId = addRoad(roads, junctions, roadId, fromId, fromId - 1, "District Connector");
                }
            }
        }
        for (int row = 1; row < 6; row++) {
            int fromId = (row - 1) * 7 + 1;
            int toId = row * 7 + 1;
            roadId = addRoad(roads, junctions, roadId, fromId, toId, "City Arterial");
            roadId = addRoad(roads, junctions, roadId, toId, fromId, "City Arterial");
        }
        roadId = addRoad(roads, junctions, roadId, 1, 9, "Curved Connector");
        roadId = addRoad(roads, junctions, roadId, 18, 26, "Curved Connector");
        addRoad(roads, junctions, roadId, 34, 42, "Curved Connector");
        return addFacilitiesAndFleet(junctions, roads);
    }

    private static int addRoad(List<CityGraphData.Road> roads, List<CityGraphData.Junction> junctions,
                               int id, int fromId, int toId, String name) {
        CityGraphData.Junction from = junctions.get(fromId - 1);
        CityGraphData.Junction to = junctions.get(toId - 1);
        double distance = distanceKm(new Coordinate(from.lat(), from.lng()), new Coordinate(to.lat(), to.lng()));
        return addRoadSegment(roads, junctions, id, fromId, toId, name,
                id % 3 == 0 ? "PRIMARY" : "SECONDARY", distance, 1.0 + (id % 4) * 0.1);
    }

    private static int addRoadSegment(List<CityGraphData.Road> roads, List<CityGraphData.Junction> junctions,
                                     int id, int fromId, int toId,
                                     String name, String roadType, double distance, double trafficMultiplier) {
        CityGraphData.Junction from = junctions.get(fromId - 1);
        CityGraphData.Junction to = junctions.get(toId - 1);
        Coordinate fromCoordinate = new Coordinate(from.lat(), from.lng());
        Coordinate toCoordinate = new Coordinate(to.lat(), to.lng());
        roads.add(new CityGraphData.Road(id, fromId, toId, name, roadType,
                distance, distance / 0.32, trafficMultiplier, false,
                curvedGeometry(fromCoordinate, toCoordinate, id % 2 == 0)));
        return id + 1;
    }

    private static CityGraphData addFacilitiesAndFleet(
            List<CityGraphData.Junction> junctions, List<CityGraphData.Road> roads) {
        List<CityGraphData.Facility> facilities = new ArrayList<>();
        List<CityGraphData.HospitalCapacity> capacities = new ArrayList<>();
        List<CityGraphData.SupplyHub> hubs = new ArrayList<>();
        List<CityGraphData.SupplyInventory> inventory = new ArrayList<>();
        String[] hospitalNames = {
                "Central General Hospital", "North General Hospital", "South Trauma Hospital",
                "East City Hospital", "West Community Hospital", "Riverside Medical Centre"
        };
        int[] icuBeds = {12, 6, 18, 4, 9, 14};
        int[] generalBeds = {84, 52, 110, 38, 67, 93};
        int[] bloodStock = {34, 18, 42, 12, 25, 30};
        int facilityId = 1;
        for (int index = 0; index < hospitalNames.length; index++) {
            CityGraphData.Junction junction = junctions.get((index * 6 + 2) % junctions.size());
            facilities.add(facility(facilityId, hospitalNames[index], Enums.FacilityType.HOSPITAL, junction));
            capacities.add(new CityGraphData.HospitalCapacity(facilityId, index % 3 + 1,
                    icuBeds[index], generalBeds[index]));
            hubs.add(new CityGraphData.SupplyHub(facilityId, 8.0 + index * 1.5, true));
            inventory.add(new CityGraphData.SupplyInventory(facilityId, "O_NEG", Enums.ItemCategory.BLOOD,
                    bloodStock[index]));
            inventory.add(new CityGraphData.SupplyInventory(facilityId, "O_POS", Enums.ItemCategory.BLOOD,
                    bloodStock[index] + 8));
            inventory.add(new CityGraphData.SupplyInventory(facilityId, "TRAUMA_KIT",
                    Enums.ItemCategory.MED_CRITICAL, 10 + index * 3));
            facilityId++;
        }
        for (int index = 0; index < 4; index++, facilityId++) {
            CityGraphData.Junction junction = junctions.get((index * 9 + 5) % junctions.size());
            facilities.add(facility(facilityId, "Community Clinic " + (index + 1),
                    Enums.FacilityType.CLINIC, junction));
        }
        for (int index = 0; index < 3; index++, facilityId++) {
            CityGraphData.Junction junction = junctions.get((index * 11 + 1) % junctions.size());
            facilities.add(facility(facilityId, "Regional Blood Bank " + (index + 1),
                    Enums.FacilityType.BLOOD_BANK, junction));
            hubs.add(new CityGraphData.SupplyHub(facilityId, 6.0 + index, true));
            inventory.add(new CityGraphData.SupplyInventory(facilityId, "O_NEG", Enums.ItemCategory.BLOOD,
                    55 + index * 17));
            inventory.add(new CityGraphData.SupplyInventory(facilityId, "A_POS", Enums.ItemCategory.BLOOD,
                    80 + index * 13));
        }
        for (int index = 0; index < 6; index++, facilityId++) {
            CityGraphData.Junction junction = junctions.get((index * 5 + 3) % junctions.size());
            facilities.add(facility(facilityId, "Medical Pharmacy " + (index + 1),
                    Enums.FacilityType.PHARMACY, junction));
            hubs.add(new CityGraphData.SupplyHub(facilityId, 5.0 + index * 0.75, index % 2 == 0));
            inventory.add(new CityGraphData.SupplyInventory(facilityId, "INSULIN",
                    Enums.ItemCategory.MED_CRITICAL, 20 + index * 4));
            inventory.add(new CityGraphData.SupplyInventory(facilityId, "FIRST_AID",
                    Enums.ItemCategory.MED_ROUTINE, 45 + index * 5));
        }

        List<CityGraphData.FleetUnit> fleet = new ArrayList<>();
        for (int index = 0; index < 18; index++) {
            Enums.UnitClass unitClass = Enums.UnitClass.values()[index / 6];
            CityGraphData.Junction home = junctions.get((index * 5 + 4) % junctions.size());
            fleet.add(new CityGraphData.FleetUnit(index + 1,
                    String.format("%s-%02d", unitClass.name(), index % 6 + 1), unitClass,
                    unitClass == Enums.UnitClass.MED_COURIER && index % 2 == 0,
                    home.zone(), home.id(), Enums.UnitStatus.IDLE));
        }
        return new CityGraphData(List.copyOf(junctions), List.copyOf(roads), List.copyOf(facilities),
                List.copyOf(capacities), List.copyOf(hubs), List.copyOf(inventory), List.copyOf(fleet));
    }

    private static CityGraphData.Facility facility(
            int id, String name, Enums.FacilityType type, CityGraphData.Junction junction) {
        return new CityGraphData.Facility(id, name, type, junction.zone(), junction.id(),
                String.format("+91-11-%04d-%04d", 2000 + id, 1000 + id), true, null);
    }

    private static List<List<Double>> curvedGeometry(Coordinate from, Coordinate to, boolean bendEast) {
        List<List<Double>> points = new ArrayList<>(5);
        double offset = bendEast ? 0.0007 : -0.0007;
        for (int step = 0; step < 5; step++) {
            double t = step / 4.0;
            double curve = Math.sin(Math.PI * t) * offset;
            double lng = from.lng() + (to.lng() - from.lng()) * t + curve;
            double lat = from.lat() + (to.lat() - from.lat()) * t + curve * 0.65;
            points.add(List.of(lng, lat));
        }
        return List.copyOf(points);
    }

    private static double distanceKm(Coordinate first, Coordinate second) {
        double latitudeDistance = (second.lat() - first.lat()) * 111.0;
        double longitudeDistance = (second.lng() - first.lng())
                * 111.0 * Math.cos(Math.toRadians((first.lat() + second.lat()) / 2.0));
        return Math.hypot(latitudeDistance, longitudeDistance);
    }

    private static String zoneFor(double lat, double lng) {
        double midLat = (BBOX_SOUTH + BBOX_NORTH) / 2.0;
        double midLng = (BBOX_WEST + BBOX_EAST) / 2.0;
        if (lat >= midLat && lng < midLng) {
            return "North";
        }
        if (lat < midLat && lng < midLng) {
            return "West";
        }
        if (lat >= midLat) {
            return "East";
        }
        return "South";
    }

    private static void validateReferences(CityGraphData graph) {
        var junctionIds = graph.junctions().stream().map(CityGraphData.Junction::id)
                .collect(java.util.stream.Collectors.toSet());
        var facilityIds = graph.facilities().stream().map(CityGraphData.Facility::id)
                .collect(java.util.stream.Collectors.toSet());
        for (CityGraphData.Road road : graph.roads()) {
            if (!junctionIds.contains(road.fromId()) || !junctionIds.contains(road.toId())) {
                throw new IllegalStateException("Road " + road.id() + " references a missing junction");
            }
        }
        for (CityGraphData.Facility facility : graph.facilities()) {
            if (!junctionIds.contains(facility.junctionId())) {
                throw new IllegalStateException("Facility " + facility.id() + " references a missing junction");
            }
        }
        for (CityGraphData.HospitalCapacity capacity : graph.hospitalCapacities()) {
            if (!facilityIds.contains(capacity.facilityId())) {
                throw new IllegalStateException("Hospital capacity references a missing facility");
            }
        }
        for (CityGraphData.SupplyHub hub : graph.supplyHubs()) {
            if (!facilityIds.contains(hub.facilityId())) {
                throw new IllegalStateException("Supply hub references a missing facility");
            }
        }
        for (CityGraphData.SupplyInventory item : graph.supplyInventory()) {
            if (!graph.supplyHubs().stream().anyMatch(hub -> hub.facilityId() == item.facilityId())) {
                throw new IllegalStateException("Supply inventory references a missing supply hub");
            }
        }
        for (CityGraphData.FleetUnit unit : graph.fleetUnits()) {
            if (!junctionIds.contains(unit.currentJunctionId())) {
                throw new IllegalStateException("Fleet unit references a missing junction");
            }
        }
    }

    private record Coordinate(double lat, double lng) {
    }
}
