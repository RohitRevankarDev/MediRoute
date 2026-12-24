package com.medroute.data;

import com.medroute.auth.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationArguments;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DemoStaffSeederTest {
    @Test
    void doesNotCreateDemoStaffOutsideDevProfile() {
        AuthService authService = mock(AuthService.class);
        Environment environment = mock(Environment.class);
        when(environment.acceptsProfiles(any(Profiles.class))).thenReturn(false);
        DemoStaffSeeder seeder = new DemoStaffSeeder(
                authService, environment, "desk@example.test", "dev-password",
                "control@example.test", "dev-password", "");

        seeder.run(mock(ApplicationArguments.class));

        verifyNoInteractions(authService);
    }

    @Test
    void refreshesOnlyConfiguredDemoAccountsInDevProfile() {
        AuthService authService = mock(AuthService.class);
        Environment environment = mock(Environment.class);
        when(environment.acceptsProfiles(any(Profiles.class))).thenReturn(true);
        DemoStaffSeeder seeder = new DemoStaffSeeder(
                authService, environment, "desk@example.test", "dev-password",
                "control@example.test", "dev-password", "7");

        seeder.run(mock(ApplicationArguments.class));

        verify(authService).ensureDemoStaff(
                "desk@example.test", "dev-password", "Demo Hospital Desk", "HOSPITAL_DESK", 7, true);
        verify(authService).ensureDemoStaff(
                "control@example.test", "dev-password", "Demo Control Room", "CONTROL_ROOM", null, true);
        verify(authService, never()).createDemoStaff(
                any(), any(), any(), any(), any());
    }
}
