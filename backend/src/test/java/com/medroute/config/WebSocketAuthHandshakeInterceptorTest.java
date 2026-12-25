package com.medroute.config;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.socket.WebSocketHandler;

import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class WebSocketAuthHandshakeInterceptorTest {
    @Test
    void guestSessionHandshakeDoesNotRequireOrDecodeJwt() {
        JwtDecoder jwtDecoder = mock(JwtDecoder.class);
        WebSocketAuthHandshakeInterceptor interceptor = new WebSocketAuthHandshakeInterceptor(jwtDecoder);
        MockHttpServletRequest servletRequest = new MockHttpServletRequest("GET", "/ws/live");
        servletRequest.setQueryString("guestSessionId=83f249a5-4905-4176-87c5-f0746a99ad90");
        var attributes = new HashMap<String, Object>();

        boolean accepted = interceptor.beforeHandshake(
                new ServletServerHttpRequest(servletRequest),
                mock(ServerHttpResponse.class),
                mock(WebSocketHandler.class),
                attributes);

        assertTrue(accepted);
        assertEquals("GUEST", attributes.get("role"));
        assertEquals("83f249a5-4905-4176-87c5-f0746a99ad90", attributes.get("guestSessionId"));
        verifyNoInteractions(jwtDecoder);
    }
}
