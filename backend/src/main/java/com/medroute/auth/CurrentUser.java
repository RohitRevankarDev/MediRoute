package com.medroute.auth;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

public record CurrentUser(long id, String role, Integer hospitalId, boolean demo) {
    public static CurrentUser from(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            return null;
        }
        try {
            Object rawHospitalId = jwt.getClaim("hospitalId");
            Integer hospitalId = rawHospitalId instanceof Number number ? number.intValue() : null;
            return new CurrentUser(Long.parseLong(jwt.getSubject()), jwt.getClaimAsString("role"),
                    hospitalId, Boolean.TRUE.equals(jwt.getClaim("demo")));
        } catch (NumberFormatException exception) {
            return null;
        }
    }
}
