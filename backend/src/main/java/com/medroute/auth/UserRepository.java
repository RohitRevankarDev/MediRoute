package com.medroute.auth;

import com.medroute.auth.AuthModels.StoredUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;

@Repository
public class UserRepository {
    private final JdbcTemplate jdbcTemplate;

    public UserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public StoredUser findByEmail(String email) {
        return findOne("WHERE email = ?", email);
    }

    public StoredUser findByGoogleSub(String googleSub) {
        return findOne("WHERE google_sub = ?", googleSub);
    }

    public StoredUser findById(long id) {
        return findOne("WHERE id = ?", id);
    }

    public StoredUser findByPhone(String phone) {
        return findOne("WHERE phone = ? AND phone_verified = TRUE AND role = 'PATIENT'", phone);
    }

    public StoredUser findPatientByPhone(String phone) {
        return findOne("WHERE phone = ? AND role = 'PATIENT'", phone);
    }

    @Transactional
    public StoredUser createOrUpdatePhonePatient(String phone, String fullName) {
        StoredUser existing = findPatientByPhone(phone);
        if (existing != null) {
            jdbcTemplate.update(
                    "UPDATE users SET full_name = ?, phone_verified = TRUE, updated_at = UTC_TIMESTAMP(3) " +
                            "WHERE id = ? AND role = 'PATIENT'",
                    fullName, existing.id());
            return findById(existing.id());
        }
        String email = "phone-" + phone + "@phone.medroute.local";
        try {
            jdbcTemplate.update(
                    "INSERT INTO users (email, password_hash, full_name, phone, phone_verified, role, " +
                            "auth_provider, is_demo, created_at, updated_at) " +
                            "VALUES (?, NULL, ?, ?, TRUE, 'PATIENT', 'LOCAL', FALSE, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                    email, fullName, phone);
        } catch (org.springframework.dao.DuplicateKeyException race) {
            StoredUser createdByConcurrentRequest = findPatientByPhone(phone);
            if (createdByConcurrentRequest == null) throw race;
            jdbcTemplate.update(
                    "UPDATE users SET full_name = ?, phone_verified = TRUE, updated_at = UTC_TIMESTAMP(3) " +
                            "WHERE id = ? AND role = 'PATIENT'",
                    fullName, createdByConcurrentRequest.id());
            return findById(createdByConcurrentRequest.id());
        }
        StoredUser created = findByEmail(email);
        if (created == null) throw new IllegalStateException("Phone account creation returned no user profile");
        return created;
    }

    public boolean findVerifiedPhoneById(long id) {
        Boolean verified = jdbcTemplate.query(
                "SELECT phone_verified AND phone IS NOT NULL FROM users WHERE id = ? AND role = 'PATIENT'",
                resultSet -> resultSet.next() && resultSet.getBoolean(1), id);
        return Boolean.TRUE.equals(verified);
    }

    public StoredUser createVerifiedPhonePatient(String phone, String fullName) {
        String digits = phone.replaceAll("\\D", "");
        String email = "phone-" + digits + "@phone.medroute.local";
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO users (email, password_hash, full_name, phone, phone_verified, role, " +
                            "auth_provider, is_demo, created_at, updated_at) " +
                            "VALUES (?, NULL, ?, ?, TRUE, 'PATIENT', 'LOCAL', FALSE, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, email);
            statement.setString(2, fullName);
            statement.setString(3, phone);
            return statement;
        }, keyHolder);
        Number id = keyHolder.getKey();
        if (id == null) throw new IllegalStateException("Phone account creation returned no user id");
        return findById(id.longValue());
    }

    public void markPhoneVerified(long userId, String phone, String fullName) {
        jdbcTemplate.update(
                "UPDATE users SET phone = ?, phone_verified = TRUE, full_name = ?, updated_at = UTC_TIMESTAMP(3) " +
                        "WHERE id = ? AND role = 'PATIENT'",
                phone, fullName, userId);
    }

    public StoredUser create(
            String email,
            String passwordHash,
            String fullName,
            String phone,
            String role,
            String authProvider,
            String googleSub,
            Integer hospitalId,
            boolean demo) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO users (email, password_hash, full_name, phone, role, auth_provider, " +
                            "google_sub, hospital_id, is_demo, created_at, updated_at) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, email);
            statement.setString(2, passwordHash);
            statement.setString(3, fullName);
            statement.setString(4, phone);
            statement.setString(5, role);
            statement.setString(6, authProvider);
            statement.setString(7, googleSub);
            statement.setObject(8, hospitalId);
            statement.setBoolean(9, demo);
            return statement;
        }, keyHolder);
        Number id = keyHolder.getKey();
        if (id == null) {
            throw new IllegalStateException("User creation did not return a generated id");
        }
        return findById(id.longValue());
    }

    public void updateGoogleProfile(long id, String email, String fullName) {
        jdbcTemplate.update(
                "UPDATE users SET email = ?, full_name = ?, updated_at = UTC_TIMESTAMP(3) " +
                        "WHERE id = ? AND auth_provider = 'GOOGLE'",
                email, fullName, id);
    }

    public int updateDemoPassword(long id, String passwordHash, String expectedRole) {
        return jdbcTemplate.update(
                "UPDATE users SET password_hash = ?, updated_at = UTC_TIMESTAMP(3) " +
                        "WHERE id = ? AND is_demo = TRUE AND auth_provider = 'LOCAL' AND role = ?",
                passwordHash, id, expectedRole);
    }

    public void updatePatientProfile(
            long id,
            String fullName,
            String phone,
            String bloodGroup,
            String emergencyContactName,
            String emergencyContactPhone,
            String allergiesNote) {
        jdbcTemplate.update(
                "UPDATE users SET full_name = ?, phone = ?, blood_group = ?, emergency_contact_name = ?, " +
                        "emergency_contact_phone = ?, allergies_note = ?, updated_at = UTC_TIMESTAMP(3) " +
                        "WHERE id = ? AND role = 'PATIENT'",
                fullName, phone, bloodGroup, emergencyContactName, emergencyContactPhone, allergiesNote, id);
    }

    private StoredUser findOne(String predicate, Object value) {
        return jdbcTemplate.query(
                "SELECT id, email, password_hash, full_name, phone, role, auth_provider, google_sub, " +
                        "hospital_id, blood_group, emergency_contact_name, emergency_contact_phone, " +
                        "allergies_note, is_demo, phone_verified FROM users " + predicate,
                resultSet -> resultSet.next()
                        ? new StoredUser(
                        resultSet.getLong("id"),
                        resultSet.getString("email"),
                        resultSet.getString("password_hash"),
                        resultSet.getString("full_name"),
                        resultSet.getString("phone"),
                        resultSet.getString("role"),
                        resultSet.getString("auth_provider"),
                        resultSet.getString("google_sub"),
                        nullableInteger(resultSet, "hospital_id"),
                        resultSet.getString("blood_group"),
                        resultSet.getString("emergency_contact_name"),
                        resultSet.getString("emergency_contact_phone"),
                        resultSet.getString("allergies_note"),
                        resultSet.getBoolean("is_demo"),
                        resultSet.getBoolean("phone_verified"))
                        : null,
                value);
    }

    private static Integer nullableInteger(java.sql.ResultSet resultSet, String column)
            throws java.sql.SQLException {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }
}
