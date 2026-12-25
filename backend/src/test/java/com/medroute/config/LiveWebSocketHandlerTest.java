package com.medroute.config;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LiveWebSocketHandlerTest {
    @Test
    void guestReceivesOnlyItsDispatchAndNoPrivateOwnershipFields() throws Exception {
        LiveWebSocketHandler handler = new LiveWebSocketHandler(JsonMapper.builder().build());
        WebSocketSession matchingGuest = guestSession("guest-a");
        WebSocketSession otherGuest = guestSession("guest-b");
        handler.afterConnectionEstablished(matchingGuest);
        handler.afterConnectionEstablished(otherGuest);

        handler.broadcast("dispatch_update", Map.of(
                "requestId", 42,
                "hospitalId", 7,
                "_ownerGuestSessionId", "guest-a",
                "_ownerUserId", 12));

        var message = org.mockito.ArgumentCaptor.forClass(TextMessage.class);
        verify(matchingGuest).sendMessage(message.capture());
        verify(otherGuest, never()).sendMessage(any(TextMessage.class));
        org.junit.jupiter.api.Assertions.assertFalse(message.getValue().getPayload().contains("_owner"));

        handler.broadcast("hospital_request", Map.of("requestId", 42, "hospitalId", 7));
        verify(matchingGuest, times(1)).sendMessage(any(TextMessage.class));
    }

    @Test
    void patientReceivesOnlyItsOwnDispatchUpdate() throws Exception {
        LiveWebSocketHandler handler = new LiveWebSocketHandler(JsonMapper.builder().build());
        WebSocketSession matchingPatient = session(Map.of("role", "PATIENT", "userId", 12L));
        WebSocketSession otherPatient = session(Map.of("role", "PATIENT", "userId", 13L));
        handler.afterConnectionEstablished(matchingPatient);
        handler.afterConnectionEstablished(otherPatient);

        handler.broadcast("dispatch_update", Map.of(
                "requestId", 42,
                "_ownerUserId", 12L,
                "_ownerGuestSessionId", "guest-a"));

        verify(matchingPatient).sendMessage(any(TextMessage.class));
        verify(otherPatient, never()).sendMessage(any(TextMessage.class));
    }

    private static WebSocketSession guestSession(String guestSessionId) {
        return session(Map.of(
                "role", "GUEST",
                "guestSessionId", guestSessionId));
    }

    private static WebSocketSession session(Map<String, Object> attributes) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getAttributes()).thenReturn(attributes);
        when(session.isOpen()).thenReturn(true);
        return session;
    }
}
