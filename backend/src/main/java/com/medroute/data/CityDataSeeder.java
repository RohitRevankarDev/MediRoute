package com.medroute.data;

import com.medroute.config.AppProperties;
import com.medroute.model.CityGraphData;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

@Component
public class CityDataSeeder implements ApplicationRunner {
    private static final System.Logger LOGGER = System.getLogger(CityDataSeeder.class.getName());
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final AppProperties appProperties;
    private final DemoFleetService demoFleetService;

    public CityDataSeeder(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            AppProperties appProperties,
            DemoFleetService demoFleetService) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.appProperties = appProperties;
        this.demoFleetService = demoFleetService;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        Integer junctionCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM junctions", Integer.class);
        if (junctionCount == null || junctionCount == 0) {
            Path graphPath = Path.of(appProperties.getCityGraphPath());
            if (!Files.isRegularFile(graphPath) && Files.isDirectory(Path.of("backend"))) {
                graphPath = Path.of("backend").resolve(graphPath);
            }
            if (!Files.isRegularFile(graphPath)) {
                throw new IllegalStateException("City graph file does not exist: " + graphPath.toAbsolutePath());
            }
            CityGraphData graph = objectMapper.readValue(Files.readString(graphPath), CityGraphData.class);
            validateGraph(graph);
            transactionTemplate.executeWithoutResult(status -> insertGraph(graph));
            LOGGER.log(System.Logger.Level.INFO, "Seeded city graph with {0} junctions and {1} roads",
                    graph.junctions().size(), graph.roads().size());
        } else {
            LOGGER.log(System.Logger.Level.INFO, "City graph already seeded; leaving existing rows unchanged");
        }
        demoFleetService.initializeDemoFleet();
    }

    private void insertGraph(CityGraphData graph) {
        jdbcTemplate.batchUpdate("INSERT INTO junctions (id, name, zone, lat, lng) VALUES (?, ?, ?, ?, ?)",
                graph.junctions().stream()
                        .map(junction -> new Object[]{junction.id(), junction.name(), junction.zone(),
                                junction.lat(), junction.lng()})
                        .toList());

        jdbcTemplate.batchUpdate(
                "INSERT INTO roads (id, from_id, to_id, name, road_type, distance_km, base_mins, " +
                        "traffic_multiplier, is_blocked, geometry_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                graph.roads().stream()
                        .map(road -> new Object[]{road.id(), road.fromId(), road.toId(), road.name(),
                                road.roadType(), road.distanceKm(), road.baseMins(), road.trafficMultiplier(),
                                road.isBlocked(), objectMapper.writeValueAsString(road.geometry())})
                        .toList());

        jdbcTemplate.batchUpdate(
                "INSERT INTO fleet_units (id, call_sign, unit_class, has_cold_chain, home_zone, " +
                        "current_junction_id, status) VALUES (?, ?, ?, ?, ?, ?, ?)",
                graph.fleetUnits().stream()
                        .map(unit -> new Object[]{unit.id(), unit.callSign(), unit.unitClass().name(),
                                unit.hasColdChain(), unit.homeZone(), unit.currentJunctionId(), unit.status().name()})
                        .toList());

        jdbcTemplate.batchUpdate(
                "INSERT INTO facilities (id, name, facility_type, zone, junction_id, phone, is_24x7, " +
                        "last_reported_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                graph.facilities().stream()
                        .map(facility -> new Object[]{facility.id(), facility.name(),
                                facility.facilityType().name(), facility.zone(), facility.junctionId(),
                                facility.phone(), facility.is24x7(), facility.lastReportedAt()})
                        .toList());

        jdbcTemplate.batchUpdate(
                "INSERT INTO hospital_capacity (facility_id, trauma_level, icu_beds, general_beds) " +
                        "VALUES (?, ?, ?, ?)",
                graph.hospitalCapacities().stream()
                        .map(capacity -> new Object[]{capacity.facilityId(), capacity.traumaLevel(),
                                capacity.icuBeds(), capacity.generalBeds()})
                        .toList());

        jdbcTemplate.batchUpdate(
                "INSERT INTO supply_hubs (facility_id, avg_prep_mins, has_cold_chain) VALUES (?, ?, ?)",
                graph.supplyHubs().stream()
                        .map(hub -> new Object[]{hub.facilityId(), hub.avgPrepMins(), hub.hasColdChain()})
                        .toList());

        jdbcTemplate.batchUpdate(
                "INSERT INTO supply_inventory (facility_id, item_code, item_category, qty_available) " +
                        "VALUES (?, ?, ?, ?)",
                graph.supplyInventory().stream()
                        .map(item -> new Object[]{item.facilityId(), item.itemCode(),
                                item.itemCategory().name(), item.qtyAvailable()})
                        .toList());
    }

    private static void validateGraph(CityGraphData graph) {
        if (graph == null || graph.junctions() == null || graph.roads() == null
                || graph.facilities() == null || graph.hospitalCapacities() == null
                || graph.supplyHubs() == null || graph.supplyInventory() == null
                || graph.fleetUnits() == null || graph.junctions().isEmpty()) {
            throw new IllegalStateException("City graph file is incomplete or has no junctions");
        }
        var junctionIds = graph.junctions().stream().map(CityGraphData.Junction::id)
                .collect(java.util.stream.Collectors.toSet());
        var facilityIds = graph.facilities().stream().map(CityGraphData.Facility::id)
                .collect(java.util.stream.Collectors.toSet());
        var supplyHubIds = graph.supplyHubs().stream().map(CityGraphData.SupplyHub::facilityId)
                .collect(java.util.stream.Collectors.toSet());
        if (graph.roads().stream().anyMatch(road ->
                !junctionIds.contains(road.fromId()) || !junctionIds.contains(road.toId()))
                || graph.facilities().stream().anyMatch(facility -> !junctionIds.contains(facility.junctionId()))
                || graph.hospitalCapacities().stream().anyMatch(capacity -> !facilityIds.contains(capacity.facilityId()))
                || graph.supplyHubs().stream().anyMatch(hub -> !facilityIds.contains(hub.facilityId()))
                || graph.supplyInventory().stream().anyMatch(item -> !supplyHubIds.contains(item.facilityId()))
                || graph.fleetUnits().stream().anyMatch(unit -> !junctionIds.contains(unit.currentJunctionId()))) {
            throw new IllegalStateException("City graph contains a dangling foreign-key reference");
        }
    }
}
