package com.medroute.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class AuthModels {
    private AuthModels() {
    }

    public record RegisterRequest(
            @NotBlank @Size(max = 160) String fullName,
            @NotBlank @Email @Size(max = 320) String email,
            @NotBlank @Size(min = 8, max = 72) String password,
            @Size(max = 40) String phone,
            @Size(max = 24) String role) {
    }

    public record LoginRequest(
            @NotBlank @Email @Size(max = 320) String email,
            @NotBlank @Size(max = 72) String password) {
    }

    public record GoogleRequest(@NotBlank @Size(max = 8192) String credential) {
    }

    public record ProfileUpdateRequest(
            @NotBlank @Size(max = 160) String fullName,
            @Size(max = 40) String phone,
            @Size(max = 20) String bloodGroup,
            @Size(max = 160) String emergencyContactName,
            @Size(max = 40) String emergencyContactPhone,
            @Size(max = 500) String allergiesNote) {
    }

    public record PatientDetailsRequest(
            @Size(max = 160) String patientDisplayName,
            @Size(max = 40) String patientContactPhone,
            @Size(max = 200) String patientGateNote) {
    }

    public record UserProfile(
            long id,
            String email,
            String fullName,
            String phone,
            String role,
            Integer hospitalId,
            String authProvider,
            String bloodGroup,
            String emergencyContactName,
            String emergencyContactPhone,
            String allergiesNote,
            boolean demo) {
    }

    public record AuthResponse(String accessToken, String tokenType, long expiresInSeconds, UserProfile user) {
    }

    public record GoogleIdentity(String subject, String email, String fullName) {
    }

    public record StoredUser(
            long id,
            String email,
            String passwordHash,
            String fullName,
            String phone,
            String role,
            String authProvider,
            String googleSub,
            Integer hospitalId,
            String bloodGroup,
            String emergencyContactName,
            String emergencyContactPhone,
            String allergiesNote,
            boolean demo) {
        public UserProfile profile() {
            return new UserProfile(id, email, fullName, phone, role, hospitalId, authProvider,
                    bloodGroup, emergencyContactName, emergencyContactPhone, allergiesNote, demo);
        }
    }
}
