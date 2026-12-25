package com.medroute.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {
    private final LiveWebSocketHandler liveWebSocketHandler;
    private final CorsConfig corsConfig;
    private final WebSocketAuthHandshakeInterceptor authHandshakeInterceptor;

    public WebSocketConfig(
            LiveWebSocketHandler liveWebSocketHandler,
            CorsConfig corsConfig,
            WebSocketAuthHandshakeInterceptor authHandshakeInterceptor) {
        this.liveWebSocketHandler = liveWebSocketHandler;
        this.corsConfig = corsConfig;
        this.authHandshakeInterceptor = authHandshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(liveWebSocketHandler, "/ws/live")
                .addInterceptors(authHandshakeInterceptor)
                .setAllowedOriginPatterns(corsConfig.webSocketAllowedOriginPatterns().toArray(String[]::new));
    }
}
