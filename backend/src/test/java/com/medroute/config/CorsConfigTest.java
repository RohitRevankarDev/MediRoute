package com.medroute.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CorsConfigTest {
    @Test
    void websocketOriginsIncludeLoopbackAndConfiguredOrigins() {
        CorsConfig corsConfig = new CorsConfig("https://medroute.example,http://localhost:3000");

        assertEquals(List.of(
                "http://localhost:3000",
                "http://127.0.0.1:3000",
                "https://medroute.example"),
                corsConfig.webSocketAllowedOriginPatterns());
    }
}
