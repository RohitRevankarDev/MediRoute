package com.medroute.auth;

import com.medroute.auth.AuthModels.StoredUser;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthServiceTest {
    @Test
    void refreshesPasswordOnlyForAnExistingDemoStaffAccountWhenEnabled() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwtService = mock(JwtService.class);
        GoogleIdentityVerifier verifier = mock(GoogleIdentityVerifier.class);
        AuthService service = new AuthService(users, encoder, jwtService, verifier);
        StoredUser existing = user(true, "stale-hash");
        StoredUser refreshed = user(true, "new-hash");
        when(users.findByEmail(existing.email())).thenReturn(existing);
        when(encoder.matches("new-demo-password", "stale-hash")).thenReturn(false);
        when(encoder.encode("new-demo-password")).thenReturn("new-hash");
        when(users.updateDemoPassword(existing.id(), "new-hash", "HOSPITAL_DESK")).thenReturn(1);
        when(users.findById(existing.id())).thenReturn(refreshed);

        StoredUser result = service.ensureDemoStaff(
                existing.email(), "new-demo-password", "Demo Desk", "HOSPITAL_DESK", 7, true);

        assertEquals("new-hash", result.passwordHash());
        verify(users).updateDemoPassword(existing.id(), "new-hash", "HOSPITAL_DESK");
    }

    @Test
    void doesNotRefreshANonDemoAccount() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        AuthService service = new AuthService(users, encoder, mock(JwtService.class),
                mock(GoogleIdentityVerifier.class));
        StoredUser existing = user(false, "user-hash");
        when(users.findByEmail(existing.email())).thenReturn(existing);

        StoredUser result = service.ensureDemoStaff(
                existing.email(), "new-demo-password", "Demo Desk", "HOSPITAL_DESK", 7, true);

        assertSame(existing, result);
        verify(users, never()).updateDemoPassword(existing.id(), "new-demo-password", "HOSPITAL_DESK");
        verify(encoder, never()).encode("new-demo-password");
    }

    private static StoredUser user(boolean demo, String passwordHash) {
        return new StoredUser(12, "desk.demo@medroute.local", passwordHash, "Demo Hospital Desk",
                "DEMO ONLY", "HOSPITAL_DESK", "LOCAL", null, 7,
                null, null, null, null, demo, false);
    }
}
