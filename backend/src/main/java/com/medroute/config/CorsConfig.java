package com.medroute.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@Configuration
public class CorsConfig implements WebMvcConfigurer {
    private final List<String> allowedOrigins;

    public CorsConfig(@Value("${app.cors-allowed-origins}") String origins) {
        this.allowedOrigins = parseOrigins(origins);
    }

    public List<String> allowedOrigins() {
        return allowedOrigins;
    }

    public List<String> webSocketAllowedOriginPatterns() {
        List<String> patterns = new ArrayList<>(
                List.of("http://localhost:3000", "http://127.0.0.1:3000"));
        patterns.addAll(allowedOrigins);
        return patterns.stream().distinct().toList();
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOrigins(allowedOrigins.toArray(String[]::new))
                .allowedMethods("GET", "POST", "PATCH", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*");
    }

    private static List<String> parseOrigins(String origins) {
        List<String> parsed = Arrays.stream(origins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .distinct()
                .toList();
        return parsed.isEmpty()
                ? Arrays.asList("http://localhost:3000", "http://127.0.0.1:3000")
                : parsed;
    }
}
