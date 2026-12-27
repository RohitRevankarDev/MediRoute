package com.medroute.data;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.DatabaseMetaData;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

@Component
public final class DispatchTrackingSchemaMigration {
    private final JdbcTemplate jdbcTemplate;

    public DispatchTrackingSchemaMigration(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void addDispatchTrackingColumns() {
        Map<String, String> userColumns = new LinkedHashMap<>();
        userColumns.put("password_hash", "VARCHAR(100) NULL");
        userColumns.put("phone", "VARCHAR(40) NULL");
        userColumns.put("phone_verified", "BOOLEAN NOT NULL DEFAULT FALSE");
        userColumns.put("auth_provider", "VARCHAR(16) NOT NULL DEFAULT 'LOCAL'");
        userColumns.put("google_sub", "VARCHAR(255) NULL");
        userColumns.put("hospital_id", "INT NULL");
        userColumns.put("blood_group", "VARCHAR(20) NULL");
        userColumns.put("emergency_contact_name", "VARCHAR(160) NULL");
        userColumns.put("emergency_contact_phone", "VARCHAR(40) NULL");
        userColumns.put("allergies_note", "VARCHAR(500) NULL");
        userColumns.put("is_demo", "BOOLEAN NOT NULL DEFAULT FALSE");
        userColumns.put("created_at", "DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)");
        userColumns.put("updated_at", "DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)");
        addMissingColumns("users", userColumns);
        jdbcTemplate.execute("ALTER TABLE dispatch_requests MODIFY COLUMN workflow_status VARCHAR(30) NULL");
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("workflow_status", "VARCHAR(30) NULL");
        columns.put("requested_at", "DATETIME(3) NULL");
        columns.put("last_escalated_at", "DATETIME(3) NULL");
        columns.put("accepted_at", "DATETIME(3) NULL");
        columns.put("dispatched_at", "DATETIME(3) NULL");
        columns.put("arriving_at", "DATETIME(3) NULL");
        columns.put("arrived_at", "DATETIME(3) NULL");
        columns.put("hospital_arrived_at", "DATETIME(3) NULL");
        columns.put("boarded_at", "DATETIME(3) NULL");
        columns.put("movement_condition_since_at", "DATETIME(3) NULL");
        columns.put("cancel_reason", "VARCHAR(120) NULL");
        columns.put("cancelled_at", "DATETIME(3) NULL");
        columns.put("hospital_id", "INT NULL");
        columns.put("hospital_name", "VARCHAR(180) NULL");
        columns.put("hospital_phone", "VARCHAR(40) NULL");
        columns.put("hospital_place_id", "VARCHAR(100) NULL");
        columns.put("hospital_source", "VARCHAR(24) NULL");
        columns.put("hospital_lat", "DOUBLE NULL");
        columns.put("hospital_lng", "DOUBLE NULL");
        columns.put("hospital_distance_km", "DOUBLE NULL");
        columns.put("hospital_eta_seconds", "INT NULL");
        columns.put("traffic_source", "VARCHAR(24) NULL");
        columns.put("traffic_delay_seconds", "INT NULL");
        columns.put("no_traffic_eta_seconds", "INT NULL");
        columns.put("traffic_level", "VARCHAR(16) NULL");
        columns.put("traffic_segments_json", "JSON NULL");
        columns.put("last_traffic_refresh_at", "DATETIME(3) NULL");
        columns.put("extended_eta_flag", "BOOLEAN NOT NULL DEFAULT FALSE");
        columns.put("sim_speed_multiplier", "DOUBLE NOT NULL DEFAULT 1");
        columns.put("leg2_traffic_source", "VARCHAR(24) NULL");
        columns.put("leg2_traffic_delay_seconds", "INT NULL");
        columns.put("leg2_traffic_level", "VARCHAR(16) NULL");
        columns.put("leg2_traffic_segments_json", "JSON NULL");
        columns.put("ambulance_id", "INT NULL");
        columns.put("vehicle_number", "VARCHAR(40) NULL");
        columns.put("ambulance_type", "VARCHAR(20) NULL");
        columns.put("driver_name", "VARCHAR(120) NULL");
        columns.put("driver_phone", "VARCHAR(40) NULL");
        columns.put("nurse_name", "VARCHAR(120) NULL");
        columns.put("initial_eta_seconds", "INT NULL");
        columns.put("remaining_eta_seconds", "INT NULL");
        columns.put("estimated_arrival_at", "DATETIME(3) NULL");
        columns.put("distance_km", "DOUBLE NULL");
        columns.put("remaining_distance_km", "DOUBLE NULL");
        columns.put("ambulance_lat", "DOUBLE NULL");
        columns.put("ambulance_lng", "DOUBLE NULL");
        columns.put("route_progress", "DOUBLE NOT NULL DEFAULT 0");
        columns.put("route_coords_json", "JSON NULL");
        columns.put("client_session_id", "VARCHAR(80) NULL");
        columns.put("patient_lat", "DOUBLE NULL");
        columns.put("patient_lng", "DOUBLE NULL");
        columns.put("patient_accuracy_meters", "DOUBLE NULL");
        columns.put("payment_status", "VARCHAR(24) NULL");
        columns.put("demo_fare_base_inr", "INT NULL");
        columns.put("demo_fare_per_km_inr", "INT NULL");
        columns.put("demo_fare_total_inr", "INT NULL");
        columns.put("payment_completed_at", "DATETIME(3) NULL");
        columns.put("patient_user_id", "BIGINT NULL");
        columns.put("guest_session_id", "VARCHAR(80) NULL");
        columns.put("patient_display_name", "VARCHAR(160) NULL");
        columns.put("patient_contact_phone", "VARCHAR(40) NULL");
        columns.put("patient_blood_group", "VARCHAR(20) NULL");
        columns.put("patient_gate_note", "VARCHAR(200) NULL");

        addMissingColumns("dispatch_requests", columns);

        Map<String, String> fleetColumns = new LinkedHashMap<>();
        fleetColumns.put("station_facility_id", "INT NULL");
        fleetColumns.put("driver_name", "VARCHAR(120) NULL");
        fleetColumns.put("driver_phone", "VARCHAR(40) NULL");
        fleetColumns.put("nurse_name", "VARCHAR(120) NULL");
        fleetColumns.put("is_demo_unit", "BOOLEAN NOT NULL DEFAULT FALSE");
        addMissingColumns("fleet_units", fleetColumns);

        Boolean indexExists = jdbcTemplate.query(
                "SELECT COUNT(*) > 0 FROM information_schema.statistics " +
                        "WHERE table_schema = DATABASE() AND table_name = 'dispatch_requests' " +
                        "AND index_name = 'idx_dispatch_session_status_created'",
                resultSet -> resultSet.next() && resultSet.getBoolean(1));
        if (!Boolean.TRUE.equals(indexExists)) {
            jdbcTemplate.execute("CREATE INDEX idx_dispatch_session_status_created "
                    + "ON dispatch_requests (client_session_id, workflow_status, requested_at)");
        }

        Boolean escalationIndexExists = jdbcTemplate.query(
                "SELECT COUNT(*) > 0 FROM information_schema.statistics " +
                        "WHERE table_schema = DATABASE() AND table_name = 'dispatch_requests' " +
                        "AND index_name = 'idx_dispatch_workflow_escalation'",
                resultSet -> resultSet.next() && resultSet.getBoolean(1));
        if (!Boolean.TRUE.equals(escalationIndexExists)) {
            jdbcTemplate.execute("CREATE INDEX idx_dispatch_workflow_escalation "
                    + "ON dispatch_requests (workflow_status, last_escalated_at, requested_at)");
        }

        Boolean fleetIndexExists = jdbcTemplate.query(
                "SELECT COUNT(*) > 0 FROM information_schema.statistics " +
                        "WHERE table_schema = DATABASE() AND table_name = 'fleet_units' " +
                        "AND index_name = 'idx_fleet_station_class_status'",
                resultSet -> resultSet.next() && resultSet.getBoolean(1));
        if (!Boolean.TRUE.equals(fleetIndexExists)) {
            jdbcTemplate.execute("CREATE INDEX idx_fleet_station_class_status "
                    + "ON fleet_units (station_facility_id, unit_class, status)");
        }

        ensureIndex("dispatch_requests", "idx_dispatch_patient_user",
                "CREATE INDEX idx_dispatch_patient_user ON dispatch_requests (patient_user_id, requested_at)");
        ensureIndex("dispatch_requests", "idx_dispatch_guest_session",
                "CREATE INDEX idx_dispatch_guest_session ON dispatch_requests (guest_session_id, requested_at)");
        Boolean patientForeignKeyExists = jdbcTemplate.query(
                "SELECT COUNT(*) > 0 FROM information_schema.key_column_usage " +
                        "WHERE table_schema = DATABASE() AND table_name = 'dispatch_requests' " +
                        "AND constraint_name = 'fk_dispatch_patient_user'",
                resultSet -> resultSet.next() && resultSet.getBoolean(1));
        if (!Boolean.TRUE.equals(patientForeignKeyExists)) {
            jdbcTemplate.execute("ALTER TABLE dispatch_requests ADD CONSTRAINT fk_dispatch_patient_user " +
                    "FOREIGN KEY (patient_user_id) REFERENCES users (id) ON DELETE SET NULL");
        }
    }

    private void addMissingColumns(String table, Map<String, String> columns) {
        Set<String> existing = jdbcTemplate.execute((ConnectionCallback<Set<String>>) connection -> {
            DatabaseMetaData metadata = connection.getMetaData();
            Set<String> names = new LinkedHashSet<>();
            try (var result = metadata.getColumns(connection.getCatalog(), null, table, null)) {
                while (result.next()) names.add(result.getString("COLUMN_NAME").toLowerCase());
            }
            return names;
        });
        for (Map.Entry<String, String> column : columns.entrySet()) {
            if (!existing.contains(column.getKey())) {
                jdbcTemplate.execute("ALTER TABLE " + table + " ADD COLUMN "
                        + column.getKey() + " " + column.getValue());
            }
        }
    }

    private void ensureIndex(String table, String index, String statement) {
        Boolean indexExists = jdbcTemplate.query(
                "SELECT COUNT(*) > 0 FROM information_schema.statistics " +
                        "WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ?",
                resultSet -> resultSet.next() && resultSet.getBoolean(1),
                table, index);
        if (!Boolean.TRUE.equals(indexExists)) {
            jdbcTemplate.execute(statement);
        }
    }
}
