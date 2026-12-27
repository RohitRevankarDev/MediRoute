package com.medroute.auth;

import com.medroute.config.CorsConfig;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.List;

@Configuration
@EnableWebSecurity
public class SecurityConfig {
    private static final String DEV_JWT_SECRET =
            "medroute-local-dev-jwt-secret-change-before-production";

    @Bean
    SecretKey jwtSecretKey(
            @Value("${security.jwt.secret:}") String configuredSecret,
            Environment environment) {
        String secret = configuredSecret;
        if (secret == null || secret.isBlank()) {
            if (environment.acceptsProfiles(org.springframework.core.env.Profiles.of("dev"))) {
                secret = DEV_JWT_SECRET;
            } else {
                throw new IllegalStateException("JWT_SECRET is required outside the dev profile.");
            }
        }
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalStateException("JWT_SECRET must contain at least 32 UTF-8 bytes.");
        }
        return new SecretKeySpec(keyBytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey key) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(key));
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKey key) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer("medroute"));
        return decoder;
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            String role = jwt.getClaimAsString("role");
            return role == null ? List.of() : List.of(new SimpleGrantedAuthority("ROLE_" + role));
        });
        return converter;
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource(CorsConfig corsConfig) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(corsConfig.allowedOrigins());
        configuration.setAllowedMethods(List.of("GET", "POST", "PATCH", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "Idempotency-Key"));
        configuration.setExposedHeaders(List.of("Authorization"));
        configuration.setAllowCredentials(false);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtAuthenticationConverter jwtAuthenticationConverter) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/api/auth/register", "/api/auth/login", "/api/auth/google",
                                "/api/auth/phone/request-otp", "/api/auth/phone/verify-otp",
                                "/api/auth/phone/sign-in",
                                "/api/health", "/api/city", "/api/nearby", "/api/traffic/status",
                                "/api/traffic/route", "/api/traffic/tiles/**", "/api/real-places/nearby",
                                "/ws/live", "/ws/live/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/requests/hospital")
                        .hasAnyRole("HOSPITAL_DESK", "CONTROL_ROOM")
                        .requestMatchers(HttpMethod.GET, "/api/requests/my-history").hasRole("PATIENT")
                        .requestMatchers(HttpMethod.GET, "/api/requests/active").hasRole("PATIENT")
                        .requestMatchers("/api/auth/me").authenticated()
                        .requestMatchers("/api/auth/profile").hasRole("PATIENT")
                        .requestMatchers("/api/dev/fleet/reset")
                        .hasAnyRole("HOSPITAL_DESK", "CONTROL_ROOM")
                        .requestMatchers(HttpMethod.GET, "/api/hospital/state")
                        .hasAnyRole("HOSPITAL_DESK", "CONTROL_ROOM")
                        .requestMatchers("/api/requests/*/accept", "/api/requests/*/decline",
                                "/api/requests/*/status", "/api/requests/*/simulation-speed",
                                "/api/requests/*/telemetry")
                        .hasAnyRole("HOSPITAL_DESK", "CONTROL_ROOM")
                        .requestMatchers("/api/roads/**", "/api/hospitals/**", "/api/units/**",
                                "/api/sim/**", "/api/benchmark/**", "/api/replay/**", "/api/export/**")
                        .hasRole("CONTROL_ROOM")
                        .requestMatchers(HttpMethod.GET, "/api/state")
                        .hasRole("CONTROL_ROOM")
                        .requestMatchers(HttpMethod.POST, "/api/requests", "/api/dispatch")
                        .hasAnyRole("PATIENT", "CONTROL_ROOM")
                        .requestMatchers(HttpMethod.POST, "/api/dispatch/*/cancel", "/api/requests/*/cancel")
                        .hasAnyRole("PATIENT", "HOSPITAL_DESK", "CONTROL_ROOM")
                        .requestMatchers(HttpMethod.PATCH, "/api/requests/*/patient-details")
                        .hasRole("PATIENT")
                        .requestMatchers(HttpMethod.PATCH, "/api/requests/*/payment")
                        .hasAnyRole("PATIENT", "HOSPITAL_DESK", "CONTROL_ROOM")
                        .requestMatchers("/api/track/**")
                        .hasAnyRole("PATIENT", "HOSPITAL_DESK", "CONTROL_ROOM")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter))
                        .authenticationEntryPoint((request, response, exception) -> {
                            response.setStatus(HttpStatus.UNAUTHORIZED.value());
                            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            response.getWriter().write(
                                    "{\"status\":401,\"error\":\"UNAUTHORIZED\",\"message\":\"Authentication is required.\"}");
                        }))
                .exceptionHandling(exceptions -> exceptions
                        .accessDeniedHandler((request, response, exception) -> {
                            response.setStatus(HttpStatus.FORBIDDEN.value());
                            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                            response.getWriter().write(
                                    "{\"status\":403,\"error\":\"FORBIDDEN\",\"message\":\"This account is not permitted to perform this action.\"}");
                        }));
        return http.build();
    }

    public static Jwt jwtFromToken(JwtDecoder decoder, String token) {
        return decoder.decode(token);
    }
}
