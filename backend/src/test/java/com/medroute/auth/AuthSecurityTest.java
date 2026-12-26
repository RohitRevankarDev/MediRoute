package com.medroute.auth;

import com.medroute.auth.AuthModels.RegisterRequest;
import com.medroute.auth.AuthModels.StoredUser;
import com.medroute.config.AppProperties;
import com.medroute.config.CorsConfig;
import com.medroute.config.LiveWebSocketHandler;
import com.medroute.data.DemoFleetService;
import com.medroute.dispatch.DispatchService;
import com.medroute.routing.TrafficRoutingService;
import com.medroute.routing.RealPlacesLookupService;
import com.medroute.sim.BenchmarkService;
import com.medroute.sim.SimulationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import com.nimbusds.jose.jwk.source.ImmutableSecret;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(
        controllers = com.medroute.api.ApiController.class,
        properties = "security.jwt.secret=test-only-medroute-signing-secret-32-bytes-minimum")
@Import({SecurityConfig.class, AuthSecurityTest.WebSocketSecurityProbeController.class})
class AuthSecurityTest {
    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;
    @MockitoBean
    private AppProperties appProperties;
    @MockitoBean
    private DispatchService dispatchService;
    @MockitoBean
    private SimulationService simulationService;
    @MockitoBean
    private BenchmarkService benchmarkService;
    @MockitoBean
    private LiveWebSocketHandler liveWebSocketHandler;
    @MockitoBean
    private DemoFleetService demoFleetService;
    @MockitoBean
    private TrafficRoutingService trafficRoutingService;
    @MockitoBean
    private RealPlacesLookupService realPlacesLookupService;
    @MockitoBean
    private AuthService authService;
    @MockitoBean
    private CorsConfig corsConfig;

    @BeforeEach
    void allowLocalFrontendOrigin() {
        when(corsConfig.allowedOrigins()).thenReturn(List.of("http://localhost:3000"));
    }

    @Test
    void hospitalAcceptAndCompleteRequireStaffAndRejectPatientRole() throws Exception {
        for (String path : List.of(
                "/api/requests/41/accept", "/api/requests/41/status",
                "/api/requests/41/simulation-speed")) {
            var request = patch(path).contentType(MediaType.APPLICATION_JSON)
                    .content(path.endsWith("/status") ? "{\"status\":\"COMPLETED\"}"
                            : path.endsWith("/simulation-speed") ? "{\"multiplier\":12}" : "{}");
            mockMvc.perform(request).andExpect(status().isUnauthorized());
            mockMvc.perform(patch(path)
                            .with(jwt().jwt(token -> token.claim("role", "PATIENT")))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(path.endsWith("/status") ? "{\"status\":\"COMPLETED\"}"
                                    : path.endsWith("/simulation-speed") ? "{\"multiplier\":12}" : "{}"))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void patientCannotReadOperationalSnapshots() throws Exception {
        mockMvc.perform(get("/api/state"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/state").with(jwt().jwt(token -> token.claim("role", "PATIENT"))))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/hospital/state").with(jwt().jwt(token -> token.claim("role", "PATIENT"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void guestWebSocketHandshakePathDoesNotRequireAuthorizationHeader() throws Exception {
        mockMvc.perform(get("/ws/live").param("guestSessionId", "guest-session"))
                .andExpect(status().isOk());
    }

    @Test
    void nearbyRealPlacesLookupIsPublicForPatientMode() throws Exception {
        when(realPlacesLookupService.findNearby(15.3647, 75.124, "emergency")).thenReturn(List.of());
        when(dispatchService.findNearbyFacilities(15.3647, 75.124, "emergency", null, null))
                .thenReturn(List.of());

        mockMvc.perform(get("/api/real-places/nearby")
                        .param("lat", "15.3647")
                        .param("lng", "75.124")
                        .param("mode", "emergency"))
                .andExpect(status().isOk());
    }

    @Test
    void hospitalDeskRequestsUseAssignedScopeAndRejectUnassignedNonDemoStaff() throws Exception {
        when(simulationService.getHospitalDeskRequests(17)).thenReturn(List.of());
        mockMvc.perform(get("/api/requests/hospital")
                        .with(jwt().jwt(token -> token.subject("17")
                                .claim("role", "HOSPITAL_DESK")
                                .claim("hospitalId", 17)
                                .claim("demo", false))
                                .authorities(new SimpleGrantedAuthority("ROLE_HOSPITAL_DESK"))))
                .andExpect(status().isOk());
        verify(simulationService).getHospitalDeskRequests(17);

        mockMvc.perform(get("/api/requests/hospital")
                        .with(jwt().jwt(token -> token.subject("18")
                                .claim("role", "HOSPITAL_DESK")
                                .claim("demo", false))
                                .authorities(new SimpleGrantedAuthority("ROLE_HOSPITAL_DESK"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void unassignedDemoDeskMayUseTheSharedLocalDemoQueue() throws Exception {
        when(simulationService.getHospitalDeskRequests(null)).thenReturn(List.of());

        mockMvc.perform(get("/api/requests/hospital")
                        .with(jwt().jwt(token -> token.subject("19")
                                .claim("role", "HOSPITAL_DESK")
                                .claim("demo", true))
                                .authorities(new SimpleGrantedAuthority("ROLE_HOSPITAL_DESK"))))
                .andExpect(status().isOk());

        verify(simulationService).getHospitalDeskRequests(null);
    }

    @Test
    void publicRegistrationRejectsRoleEscalationBeforeCreatingAnAccount() {
        UserRepository users = mock(UserRepository.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        JwtService jwtService = mock(JwtService.class);
        GoogleIdentityVerifier verifier = mock(GoogleIdentityVerifier.class);
        AuthService service = new AuthService(users, encoder, jwtService, verifier);

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.register(new RegisterRequest(
                        "Demo Admin", "admin@example.test", "long-test-password", null, "CONTROL_ROOM")));

        assertEquals(400, error.getStatusCode().value());
        verifyNoInteractions(users, encoder, jwtService, verifier);
    }

    @Test
    void issuedJwtValidatesIssuerExpiryAndSignature() {
        SecretKey key = new SecretKeySpec(
                "test-only-medroute-signing-secret-32-bytes-minimum".getBytes(StandardCharsets.UTF_8),
                "HmacSHA256");
        NimbusJwtEncoder encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        JwtDecoder decoder = new SecurityConfig().jwtDecoder(key);
        JwtService service = new JwtService(encoder);
        StoredUser user = new StoredUser(12, "patient@example.test", null, "Demo Patient",
                null, "PATIENT", "LOCAL", null, null, null, null, null, null, true, false);

        Jwt decoded = decoder.decode(service.issue(user));

        assertEquals("12", decoded.getSubject());
        assertEquals("PATIENT", decoded.getClaimAsString("role"));
        assertEquals("medroute", decoded.getClaimAsString("iss"));

        Instant now = Instant.now();
        String expired = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder()
                        .issuer("medroute")
                        .subject("12")
                        .issuedAt(now.minusSeconds(180))
                        .expiresAt(now.minusSeconds(120))
                        .build())).getTokenValue();
        assertThrows(JwtValidationException.class, () -> decoder.decode(expired));
        String[] tokenSegments = decoded.getTokenValue().split("\\.");
        String changedSignature = (tokenSegments[2].charAt(0) == 'A' ? "B" : "A")
                + tokenSegments[2].substring(1);
        assertThrows(JwtException.class, () -> decoder.decode(
                tokenSegments[0] + "." + tokenSegments[1] + "." + changedSignature));
    }

    @RestController
    static class WebSocketSecurityProbeController {
        @GetMapping("/ws/live")
        void guestHandshakePath() {}
    }
}
