package com.medroute.auth;

import com.medroute.auth.AuthModels.AuthResponse;
import com.medroute.auth.AuthModels.GoogleIdentity;
import com.medroute.auth.AuthModels.LoginRequest;
import com.medroute.auth.AuthModels.PatientPhoneSignInRequest;
import com.medroute.auth.AuthModels.ProfileUpdateRequest;
import com.medroute.auth.AuthModels.RegisterRequest;
import com.medroute.auth.AuthModels.StoredUser;
import com.medroute.auth.AuthModels.UserProfile;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

@Service
public class AuthService {
    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final GoogleIdentityVerifier googleVerifier;

    public AuthService(
            UserRepository users,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            GoogleIdentityVerifier googleVerifier) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.googleVerifier = googleVerifier;
    }

    public AuthResponse register(RegisterRequest request) {
        if (request.role() != null && !"PATIENT".equalsIgnoreCase(request.role().trim())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Public registration can only create patient accounts.");
        }
        requireBcryptLength(request.password());
        String email = normalizeEmail(request.email());
        if (users.findByEmail(email) != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An account with this email already exists.");
        }
        String fullName = request.fullName().trim();
        if (fullName.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Full name is required.");
        }
        StoredUser user = users.create(email, passwordEncoder.encode(request.password()), fullName,
                optional(request.phone()), "PATIENT", "LOCAL", null, null, false);
        return issue(user);
    }

    public AuthResponse login(LoginRequest request) {
        StoredUser user = users.findByEmail(normalizeEmail(request.email()));
        if (user == null || user.passwordHash() == null
                || !passwordEncoder.matches(request.password(), user.passwordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Email or password is incorrect.");
        }
        return issue(user);
    }

    public AuthResponse signInPatientByPhone(PatientPhoneSignInRequest request) {
        String phone = request.phone().replaceAll("\\D", "");
        if (phone.startsWith("91") && phone.length() == 12) phone = phone.substring(2);
        if (!phone.matches("[6-9][0-9]{9}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Enter a valid 10-digit Indian mobile number.");
        }
        StoredUser user = users.createOrUpdatePhonePatient(phone, request.fullName().trim());
        return issue(user);
    }

    public AuthResponse googleLogin(String credential) {
        GoogleIdentity identity = googleVerifier.verify(credential);
        String email = normalizeEmail(identity.email());
        StoredUser user = users.findByGoogleSub(identity.subject());
        if (user != null) {
            StoredUser emailOwner = users.findByEmail(email);
            if (emailOwner != null && emailOwner.id() != user.id()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "This Google email is associated with a different account.");
            }
            users.updateGoogleProfile(user.id(), email, identity.fullName());
            user = users.findById(user.id());
        } else {
            StoredUser emailOwner = users.findByEmail(email);
            if (emailOwner != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "This email already has an account. Sign in with its existing provider.");
            }
            user = users.create(email, null, identity.fullName(), null,
                    "PATIENT", "GOOGLE", identity.subject(), null, false);
        }
        return issue(user);
    }

    public UserProfile getProfile(long userId) {
        StoredUser user = users.findById(userId);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "The account is no longer available.");
        }
        return user.profile();
    }

    public boolean hasVerifiedPhone(long userId) {
        return users.findVerifiedPhoneById(userId);
    }

    public UserProfile updateProfile(long userId, ProfileUpdateRequest request) {
        users.updatePatientProfile(userId, request.fullName().trim(), optional(request.phone()),
                optional(request.bloodGroup()), optional(request.emergencyContactName()),
                optional(request.emergencyContactPhone()), optional(request.allergiesNote()));
        return getProfile(userId);
    }

    public StoredUser createDemoStaff(
            String email, String password, String name, String role, Integer hospitalId) {
        return ensureDemoStaff(email, password, name, role, hospitalId, false);
    }

    public StoredUser ensureDemoStaff(
            String email,
            String password,
            String name,
            String role,
            Integer hospitalId,
            boolean refreshExistingDemoPassword) {
        String normalizedEmail = normalizeEmail(email);
        StoredUser existing = users.findByEmail(normalizedEmail);
        if (password == null || password.isBlank()) {
            return existing;
        }
        requireBcryptLength(password);
        if (existing != null) {
            boolean eligibleForRefresh = refreshExistingDemoPassword
                    && existing.demo()
                    && role.equals(existing.role())
                    && "LOCAL".equals(existing.authProvider());
            if (eligibleForRefresh && (existing.passwordHash() == null
                    || !passwordEncoder.matches(password, existing.passwordHash()))) {
                int updated = users.updateDemoPassword(
                        existing.id(), passwordEncoder.encode(password), role);
                if (updated != 1) {
                    throw new IllegalStateException(
                            "The existing demo staff account could not be safely refreshed");
                }
                StoredUser refreshed = users.findById(existing.id());
                if (refreshed == null) {
                    throw new IllegalStateException("The refreshed demo staff account could not be loaded");
                }
                return refreshed;
            }
            return existing;
        }
        return users.create(normalizedEmail, passwordEncoder.encode(password), name,
                "DEMO ONLY", role, "LOCAL", null, hospitalId, true);
    }

    private AuthResponse issue(StoredUser user) {
        if (user == null) {
            throw new IllegalStateException("Authentication did not return a user profile");
        }
        return new AuthResponse(jwtService.issue(user), "Bearer",
                JwtService.TOKEN_LIFETIME_SECONDS, user.profile());
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static String optional(String value) {
        if (value == null || value.isBlank()) return null;
        return value.trim();
    }

    private static void requireBcryptLength(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Password must be no more than 72 UTF-8 bytes.");
        }
    }
}
