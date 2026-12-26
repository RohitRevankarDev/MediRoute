package com.medroute.auth;

import com.medroute.auth.AuthModels.AuthResponse;
import com.medroute.auth.AuthModels.PhoneOtpResponse;
import com.medroute.auth.AuthModels.StoredUser;
import com.medroute.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

@Service
public class PhoneOtpService {
    private static final int RESEND_COOLDOWN_SECONDS = 30;
    private static final int OTP_LIFETIME_SECONDS = 300;
    private static final int MAX_ATTEMPTS = 5;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final UserRepository users;
    private final JwtService jwtService;
    private final AppProperties properties;
    private final SecureRandom random = new SecureRandom();

    public PhoneOtpService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            UserRepository users,
            JwtService jwtService,
            AppProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.users = users;
        this.jwtService = jwtService;
        this.properties = properties;
    }

    public PhoneOtpResponse request(String fullName, String tenDigitPhone) {
        if (!properties.isDemoOtpEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "SMS verification is unavailable. Configure an SMS provider or enable DEMO_OTP_ENABLED for demo use.");
        }
        String name = fullName.trim();
        String phone = normalizePhone(tenDigitPhone);
        Instant now = Instant.now();
        List<Instant> existing = jdbcTemplate.query(
                "SELECT requested_at FROM phone_otp_verifications WHERE phone = ?",
                (rs, row) -> rs.getTimestamp(1).toInstant(), phone);
        if (!existing.isEmpty()) {
            long secondsSince = Duration.between(existing.getFirst(), now).toSeconds();
            if (secondsSince < RESEND_COOLDOWN_SECONDS) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "Wait " + (RESEND_COOLDOWN_SECONDS - secondsSince) + " seconds before requesting another OTP.");
            }
        }
        String otp = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        jdbcTemplate.update(
                "INSERT INTO phone_otp_verifications (phone, full_name, code_hash, requested_at, expires_at, attempts) " +
                        "VALUES (?, ?, ?, UTC_TIMESTAMP(3), DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? SECOND), 0) " +
                        "ON DUPLICATE KEY UPDATE full_name = VALUES(full_name), code_hash = VALUES(code_hash), " +
                        "requested_at = VALUES(requested_at), expires_at = VALUES(expires_at), attempts = 0",
                phone, name, hash(phone, otp), OTP_LIFETIME_SECONDS);
        return new PhoneOtpResponse(true, otp, RESEND_COOLDOWN_SECONDS,
                "Demo OTP: " + otp + " — SMS disabled in prototype");
    }

    public AuthResponse verify(String tenDigitPhone, String otp) {
        String phone = normalizePhone(tenDigitPhone);
        Verification result = transactionTemplate.execute(status -> {
            List<OtpRecord> records = jdbcTemplate.query(
                    "SELECT full_name, code_hash, expires_at, attempts FROM phone_otp_verifications " +
                            "WHERE phone = ? FOR UPDATE",
                    (rs, row) -> new OtpRecord(rs.getString("full_name"), rs.getString("code_hash"),
                            rs.getTimestamp("expires_at").toInstant(), rs.getInt("attempts")), phone);
            if (records.isEmpty()) return new Verification(null, HttpStatus.UNAUTHORIZED, "Request a new OTP.");
            OtpRecord record = records.getFirst();
            if (record.expiresAt().isBefore(Instant.now())) {
                jdbcTemplate.update("DELETE FROM phone_otp_verifications WHERE phone = ?", phone);
                return new Verification(null, HttpStatus.UNAUTHORIZED, "That OTP expired. Request another code.");
            }
            if (record.attempts() >= MAX_ATTEMPTS) {
                jdbcTemplate.update("DELETE FROM phone_otp_verifications WHERE phone = ?", phone);
                return new Verification(null, HttpStatus.TOO_MANY_REQUESTS, "Too many incorrect attempts. Request a new OTP.");
            }
            jdbcTemplate.update("UPDATE phone_otp_verifications SET attempts = attempts + 1 WHERE phone = ?", phone);
            if (!MessageDigest.isEqual(hash(phone, otp).getBytes(StandardCharsets.US_ASCII),
                    record.codeHash().getBytes(StandardCharsets.US_ASCII))) {
                return new Verification(null, HttpStatus.UNAUTHORIZED, "The OTP is incorrect.");
            }
            StoredUser user = users.findPatientByPhone(phone);
            if (user == null) user = users.createVerifiedPhonePatient(phone, record.fullName());
            else users.markPhoneVerified(user.id(), phone, record.fullName());
            jdbcTemplate.update("DELETE FROM phone_otp_verifications WHERE phone = ?", phone);
            return new Verification(user, null, null);
        });
        if (result == null || result.user() == null) {
            throw new ResponseStatusException(result == null ? HttpStatus.INTERNAL_SERVER_ERROR : result.errorStatus(),
                    result == null ? "Phone verification failed." : result.message());
        }
        StoredUser user = users.findById(result.user().id());
        return new AuthResponse(jwtService.issue(user), "Bearer", JwtService.TOKEN_LIFETIME_SECONDS, user.profile());
    }

    private static String normalizePhone(String phone) {
        return "+91" + phone.trim();
    }

    private static String hash(String phone, String otp) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((phone + ":" + otp).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private record OtpRecord(String fullName, String codeHash, Instant expiresAt, int attempts) { }
    private record Verification(StoredUser user, HttpStatus errorStatus, String message) { }
}
