package com.medroute.config;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;
import java.util.Set;

@Component
public class WebSocketAuthHandshakeInterceptor implements HandshakeInterceptor {
    private final JwtDecoder jwtDecoder;

    public WebSocketAuthHandshakeInterceptor(JwtDecoder jwtDecoder) {
        this.jwtDecoder = jwtDecoder;
    }

    @Override
    public boolean beforeHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Map<String, Object> attributes) {
        var query = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
        String token = query.getFirst("access_token");
        if (token != null && !token.isBlank()) {
            try {
                Jwt jwt = jwtDecoder.decode(token);
                String role = jwt.getClaimAsString("role");
                if (role == null || !Set.of("PATIENT", "HOSPITAL_DESK", "CONTROL_ROOM").contains(role)) {
                    return false;
                }
                attributes.put("role", role);
                attributes.put("userId", Long.parseLong(jwt.getSubject()));
                attributes.put("hospitalId", jwt.getClaim("hospitalId"));
                return true;
            } catch (JwtException | NumberFormatException exception) {
                return false;
            }
        }
        String guestSessionId = query.getFirst("guestSessionId");
        if (guestSessionId == null || guestSessionId.isBlank() || guestSessionId.length() > 80) {
            return false;
        }
        attributes.put("role", "GUEST");
        attributes.put("guestSessionId", guestSessionId);
        return true;
    }

    @Override
    public void afterHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Exception exception) {
    }
}
