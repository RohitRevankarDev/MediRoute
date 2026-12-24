package com.medroute.config;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArraySet;

@Component
public class LiveWebSocketHandler extends TextWebSocketHandler {
    private static final System.Logger LOGGER =
            System.getLogger(LiveWebSocketHandler.class.getName());

    private final CopyOnWriteArraySet<WebSocketSession> sessions = new CopyOnWriteArraySet<>();
    private final ObjectMapper objectMapper;

    public LiveWebSocketHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        sessions.add(session);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        sessions.remove(session);
        LOGGER.log(System.Logger.Level.WARNING,
                "WebSocket transport failed for session {0}: {1}",
                session.getId(), exception.getMessage());
        if (session.isOpen()) {
            try {
                session.close(CloseStatus.SERVER_ERROR);
            } catch (IOException closeException) {
                LOGGER.log(System.Logger.Level.WARNING,
                        "Could not close failed WebSocket session {0}: {1}",
                        session.getId(), closeException.getMessage());
            }
        }
    }

    public void broadcast(String eventType, Object data) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("type", eventType);
        envelope.put("timestamp", Instant.now().toString());
        for (WebSocketSession session : sessions) {
            if (!mayReceive(session, eventType, data)) continue;
            envelope.put("data", safePayload(data));
            synchronized (session) {
                if (!session.isOpen()) {
                    sessions.remove(session);
                    continue;
                }
                try {
                    session.sendMessage(new TextMessage(objectMapper.writeValueAsString(envelope)));
                } catch (IOException | IllegalStateException exception) {
                    sessions.remove(session);
                    LOGGER.log(System.Logger.Level.WARNING,
                            "Removing WebSocket session {0} after send failure: {1}",
                            session.getId(), exception.getMessage());
                }
            }
        }
    }

    private static boolean mayReceive(WebSocketSession session, String eventType, Object data) {
        Map<String, Object> attributes = session.getAttributes();
        String role = (String) attributes.get("role");
        if ("CONTROL_ROOM".equals(role)) return true;
        if ("HOSPITAL_DESK".equals(role)) {
            if (data instanceof Map<?, ?> dispatch && "dispatch_update".equals(eventType)) {
                Object scopedHospitalId = attributes.get("hospitalId");
                return scopedHospitalId == null || scopedHospitalId.equals(dispatch.get("hospitalId"));
            }
            return false;
        }
        if (!"dispatch_update".equals(eventType) || !(data instanceof Map<?, ?> dispatch)) {
            return false;
        }
        if ("PATIENT".equals(role)) {
            Object ownerId = dispatch.get("_ownerUserId");
            Object userId = attributes.get("userId");
            return ownerId instanceof Number owner && userId instanceof Number user
                    && owner.longValue() == user.longValue();
        }
        return "GUEST".equals(role)
                && attributes.get("guestSessionId") != null
                && attributes.get("guestSessionId").equals(dispatch.get("_ownerGuestSessionId"));
    }

    private static Object safePayload(Object data) {
        if (!(data instanceof Map<?, ?> source)) return data;
        Map<String, Object> safe = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            if (key instanceof String name && !name.startsWith("_owner")) {
                safe.put(name, value);
            }
        });
        return safe;
    }
}
