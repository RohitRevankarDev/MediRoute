package com.medroute;

import com.medroute.dispatch.DispatchService;
import com.medroute.model.DispatchModels.CreateRequestCommand;
import com.medroute.model.DispatchModels.DispatchOutcome;
import com.medroute.model.DispatchModels.RouteResult;
import com.medroute.model.Enums;
import com.medroute.router.GraphRouterService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_TESTS", matches = "true")
class ConcurrencyRaceTest {
    private static final int THREAD_COUNT = 20;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private GraphRouterService graphRouterService;

    @Autowired
    private ObjectMapper objectMapper;

    private String testPrefix;
    private String testSimRunId;
    private int originJunctionId;
    private Integer fixtureFacilityId;
    private List<Integer> fixtureUnitIds = new ArrayList<>();
    private Set<Integer> excludedExistingAmbulanceIds = Set.of();

    @BeforeEach
    void createIsolatedFixture() {
        testPrefix = "race-" + UUID.randomUUID() + "-";
        testSimRunId = "race-run-" + UUID.randomUUID();
        originJunctionId = jdbcTemplate.queryForObject(
                "SELECT id FROM junctions ORDER BY id LIMIT 1", Integer.class);
        fixtureFacilityId = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(id), 0) + 1 FROM facilities", Integer.class);
        Integer firstUnitId = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(id), 0) + 1 FROM fleet_units", Integer.class);
        excludedExistingAmbulanceIds = Set.copyOf(jdbcTemplate.query(
                "SELECT id FROM fleet_units WHERE unit_class = 'ALS_AMB'",
                (resultSet, rowNumber) -> resultSet.getInt("id")));
        jdbcTemplate.update(
                "INSERT INTO facilities (id, name, facility_type, zone, junction_id, phone, " +
                        "is_24x7, last_reported_at) VALUES (?, ?, 'HOSPITAL', ?, ?, NULL, TRUE, NOW())",
                fixtureFacilityId, "Race Test Hospital", "Race Test", originJunctionId);
        jdbcTemplate.update(
                "INSERT INTO hospital_capacity (facility_id, trauma_level, icu_beds, general_beds) " +
                        "VALUES (?, 3, 2, 0)",
                fixtureFacilityId);
        for (int index = 0; index < 3; index++) {
            int unitId = firstUnitId + index;
            fixtureUnitIds.add(unitId);
            jdbcTemplate.update(
                    "INSERT INTO fleet_units (id, call_sign, unit_class, has_cold_chain, home_zone, " +
                            "current_junction_id, status) VALUES (?, ?, 'ALS_AMB', FALSE, ?, ?, 'IDLE')",
                    unitId, "RT-" + UUID.randomUUID().toString().substring(0, 20) + "-" + index,
                    "Race Test", originJunctionId);
        }
    }

    @AfterEach
    void removeIsolatedFixture() {
        if (testPrefix == null) {
            return;
        }
        List<Long> requestIds = jdbcTemplate.query(
                "SELECT id FROM dispatch_requests WHERE idempotency_key LIKE ? ORDER BY id",
                (resultSet, rowNumber) -> resultSet.getLong("id"),
                testPrefix + "%");
        if (!requestIds.isEmpty()) {
            String placeholders = String.join(", ", java.util.Collections.nCopies(requestIds.size(), "?"));
            List<List<Integer>> edgeLists = jdbcTemplate.query(
                    "SELECT leg1_path_json, leg2_path_json FROM dispatch_assignments " +
                            "WHERE request_id IN (" + placeholders + ")",
                    resultSet -> {
                        List<List<Integer>> routes = new ArrayList<>();
                        while (resultSet.next()) {
                            LinkedHashSet<Integer> edges = new LinkedHashSet<>();
                            addRouteEdges(resultSet.getString("leg1_path_json"), edges);
                            addRouteEdges(resultSet.getString("leg2_path_json"), edges);
                            routes.add(List.copyOf(edges));
                        }
                        return routes;
                    },
                    requestIds.toArray());
            edgeLists.forEach(graphRouterService::releaseActiveEdges);
            jdbcTemplate.update(
                    "DELETE FROM simulation_events WHERE sim_run_id = ?", testSimRunId);
            jdbcTemplate.update(
                    "DELETE FROM dispatch_assignments WHERE request_id IN (" + placeholders + ")",
                    requestIds.toArray());
            jdbcTemplate.update(
                    "DELETE FROM resource_holds WHERE request_id IN (" + placeholders + ")",
                    requestIds.toArray());
            jdbcTemplate.update(
                    "DELETE FROM dispatch_requests WHERE id IN (" + placeholders + ")",
                    requestIds.toArray());
        }
        if (fixtureFacilityId != null) {
            jdbcTemplate.update("DELETE FROM hospital_capacity WHERE facility_id = ?", fixtureFacilityId);
            jdbcTemplate.update("DELETE FROM facilities WHERE id = ?", fixtureFacilityId);
        }
        if (!fixtureUnitIds.isEmpty()) {
            String placeholders = String.join(", ", java.util.Collections.nCopies(fixtureUnitIds.size(), "?"));
            jdbcTemplate.update(
                    "DELETE FROM fleet_units WHERE id IN (" + placeholders + ")",
                    fixtureUnitIds.toArray());
        }
    }

    @Test
    void twentyConcurrentP1RequestsCannotDoubleBookTheUnitOrTwoIcuBeds() throws Exception {
        CountDownLatch ready = new CountDownLatch(THREAD_COUNT);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(THREAD_COUNT);
        List<Future<DispatchOutcome>> futures = new ArrayList<>();
        try {
            for (int index = 0; index < THREAD_COUNT; index++) {
                int requestIndex = index;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Race test start latch timed out");
                    }
                    CreateRequestCommand command = new CreateRequestCommand(
                            testPrefix + requestIndex,
                            Enums.RequestType.EMERGENCY,
                            Enums.PriorityTier.P1,
                            originJunctionId,
                            fixtureFacilityId,
                            Enums.UnitClass.ALS_AMB.name(),
                            "ICU_BED",
                            null,
                            false,
                            Enums.EngineMode.DIJKSTRA,
                            testSimRunId,
                            0.0);
                    return dispatchService.createAndDispatchRequest(
                            command, excludedExistingAmbulanceIds);
                }));
            }
            assertTrue(ready.await(20, TimeUnit.SECONDS), "Workers did not reach the start latch");
            start.countDown();
            List<DispatchOutcome> outcomes = new ArrayList<>();
            for (Future<DispatchOutcome> future : futures) {
                outcomes.add(future.get(60, TimeUnit.SECONDS));
            }

            List<DispatchOutcome> assigned = outcomes.stream().filter(DispatchOutcome::assigned).toList();
            assertEquals(THREAD_COUNT, outcomes.size());
            assertTrue(assigned.size() <= 2, "Only two ICU beds are available");
            assertEquals(assigned.size(),
                    assigned.stream().map(DispatchOutcome::unitId).distinct().count(),
                    "An ambulance unit was assigned more than once");
            assertTrue(outcomes.stream().filter(outcome -> !outcome.assigned())
                    .allMatch(outcome -> "QUEUED".equals(outcome.status())),
                    "Unassigned requests must remain queued");

            Integer remainingBeds = jdbcTemplate.queryForObject(
                    "SELECT icu_beds FROM hospital_capacity WHERE facility_id = ?",
                    Integer.class, fixtureFacilityId);
            Integer heldBeds = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM resource_holds WHERE facility_id = ? " +
                            "AND resource_type = 'ICU_BED' AND hold_status = 'HELD' " +
                            "AND request_id IN (SELECT id FROM dispatch_requests WHERE idempotency_key LIKE ?)",
                    Integer.class, fixtureFacilityId, testPrefix + "%");
            assertTrue(remainingBeds != null && remainingBeds >= 0);
            assertEquals(2 - assigned.size(), remainingBeds);
            assertEquals(assigned.size(), heldBeds);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS),
                    "Race test workers did not terminate");
        }
    }

    private void addRouteEdges(String routeJson, Set<Integer> destination) {
        if (routeJson == null) {
            return;
        }
        RouteResult route = objectMapper.readValue(routeJson, RouteResult.class);
        destination.addAll(route.edgeIds());
    }
}
