package com.medroute.data;

import com.medroute.config.AppProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;

@Service
public class DemoFleetService {
    private static final System.Logger LOGGER = System.getLogger(DemoFleetService.class.getName());
    private static final int READY_ALS_UNITS_PER_HOSPITAL = 2;
    private static final String STALE_UNIT_PREDICATE =
            "NOT EXISTS (SELECT 1 FROM dispatch_requests live " +
                    "WHERE live.ambulance_id = u.id " +
                    "AND live.workflow_status IN ('ACCEPTED', 'DISPATCHED', 'ARRIVING')) " +
            "AND NOT EXISTS (SELECT 1 FROM dispatch_assignments da " +
                    "JOIN dispatch_requests legacy ON legacy.id = da.request_id " +
                    "WHERE da.unit_id = u.id " +
                    "AND da.id = (SELECT MAX(last_assignment.id) FROM dispatch_assignments last_assignment " +
                    "WHERE last_assignment.request_id = legacy.id) " +
                    "AND legacy.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST'))";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final AppProperties appProperties;

    public DemoFleetService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            AppProperties appProperties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.appProperties = appProperties;
    }

    public void initializeDemoFleet() {
        if (!appProperties.isDemoFleetEnabled()) {
            LOGGER.log(System.Logger.Level.INFO, "Demo fleet seeding is disabled");
            return;
        }
        Integer added = transactionTemplate.execute(status -> {
            int released = resetStaleUnitsInTransaction();
            int seeded = seedReadyUnitsInTransaction();
            return released + seeded;
        });
        LOGGER.log(System.Logger.Level.INFO,
                "Demo fleet startup check completed; {0} units released or added", added);
    }

    public int resetStaleUnits() {
        Integer released = transactionTemplate.execute(status -> resetStaleUnitsInTransaction());
        return released == null ? 0 : released;
    }

    private int resetStaleUnitsInTransaction() {
        return jdbcTemplate.update(
                "UPDATE fleet_units u LEFT JOIN facilities f ON f.id = u.station_facility_id " +
                        "SET u.status = 'IDLE', " +
                        "u.current_junction_id = COALESCE(f.junction_id, u.current_junction_id) " +
                        "WHERE u.status IN ('EN_ROUTE_PICKUP', 'EN_ROUTE_DEST') AND " + STALE_UNIT_PREDICATE);
    }

    private int seedReadyUnitsInTransaction() {
        List<HospitalStation> hospitals = jdbcTemplate.query(
                "SELECT id, name, zone, junction_id FROM facilities " +
                        "WHERE facility_type = 'HOSPITAL' ORDER BY id",
                (resultSet, rowNumber) -> new HospitalStation(
                        resultSet.getInt("id"),
                        resultSet.getString("name"),
                        resultSet.getString("zone"),
                        resultSet.getInt("junction_id")));
        if (hospitals.isEmpty()) {
            LOGGER.log(System.Logger.Level.WARNING, "No hospitals were found; demo fleet was not seeded");
            return 0;
        }

        Integer nextUnitId = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(id), 0) + 1 FROM fleet_units", Integer.class);
        Integer nextPlateNumber = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(CAST(SUBSTRING(call_sign, 10) AS UNSIGNED)), 1000) + 1 " +
                        "FROM fleet_units WHERE call_sign LIKE 'KA-25-EM-%'",
                Integer.class);
        int unitId = nextUnitId == null ? 1 : nextUnitId;
        int plateNumber = nextPlateNumber == null ? 1001 : nextPlateNumber;
        int added = 0;

        for (HospitalStation hospital : hospitals) {
            Integer readyUnits = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM fleet_units WHERE station_facility_id = ? " +
                            "AND unit_class = 'ALS_AMB' AND status = 'IDLE'",
                    Integer.class, hospital.id());
            int readyCount = readyUnits == null ? 0 : readyUnits;
            while (readyCount < READY_ALS_UNITS_PER_HOSPITAL) {
                String plate = String.format(Locale.ROOT, "KA-25-EM-%04d", plateNumber);
                String crewNumber = String.format(Locale.ROOT, "%04d", plateNumber);
                jdbcTemplate.update(
                        "INSERT INTO fleet_units (id, call_sign, unit_class, has_cold_chain, home_zone, " +
                                "current_junction_id, status, station_facility_id, driver_name, driver_phone, " +
                                "nurse_name, is_demo_unit) VALUES (?, ?, 'ALS_AMB', FALSE, ?, ?, 'IDLE', ?, ?, " +
                                "'DEMO ONLY', ?, TRUE)",
                        unitId, plate, hospital.zone(), hospital.junctionId(), hospital.id(),
                        "Demo Driver " + crewNumber, "Demo Paramedic " + crewNumber);
                unitId++;
                plateNumber++;
                readyCount++;
                added++;
                LOGGER.log(System.Logger.Level.INFO,
                        "Seeded demo ALS unit {0} at {1}", plate, hospital.name());
            }
        }
        return added;
    }

    private record HospitalStation(int id, String name, String zone, int junctionId) {
    }
}
