package com.medroute.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class RateLimitFilter extends OncePerRequestFilter {
    private static final long WINDOW_NANOS = 60_000_000_000L;
    private static final int GENERAL_LIMIT = 300;
    private static final int REQUEST_LIMIT = 30;
    private static final String RATE_LIMIT_BODY =
            "{\"error\":\"RATE_LIMIT_EXCEEDED\",\"message\":\"Too many requests; retry later.\"}";

    private final Map<String, WindowBucket> buckets = new ConcurrentHashMap<>();
    private final AtomicLong requestCount = new AtomicLong();
    private final CorsConfig corsConfig;

    public RateLimitFilter(CorsConfig corsConfig) {
        this.corsConfig = corsConfig;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        return "OPTIONS".equalsIgnoreCase(request.getMethod())
                || "/api/health".equals(path)
                || "/ws/live".equals(path);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        long now = System.nanoTime();
        String ip = request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
        if (!consume(ip + ":general", GENERAL_LIMIT, now)) {
            reject(request, response);
            return;
        }
        if ("POST".equalsIgnoreCase(request.getMethod())
                && "/api/requests".equals(request.getServletPath())
                && !consume(ip + ":dispatch", REQUEST_LIMIT, now)) {
            reject(request, response);
            return;
        }
        cleanupOccasionally(now);
        filterChain.doFilter(request, response);
    }

    private boolean consume(String key, int limit, long now) {
        WindowBucket bucket = buckets.computeIfAbsent(key, ignored -> new WindowBucket());
        synchronized (bucket) {
            bucket.lastTouchedNanos = now;
            while (!bucket.timestamps.isEmpty()
                    && now - bucket.timestamps.peekFirst() >= WINDOW_NANOS) {
                bucket.timestamps.removeFirst();
            }
            if (bucket.timestamps.size() >= limit) {
                return false;
            }
            bucket.timestamps.addLast(now);
            return true;
        }
    }

    private void cleanupOccasionally(long now) {
        if ((requestCount.incrementAndGet() & 127L) != 0L) {
            return;
        }
        buckets.entrySet().removeIf(entry ->
                now - entry.getValue().lastTouchedNanos >= WINDOW_NANOS * 2);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        String origin = request.getHeader("Origin");
        if (origin != null && corsConfig.allowedOrigins().contains(origin)) {
            response.setHeader("Access-Control-Allow-Origin", origin);
            response.setHeader("Vary", "Origin");
        }
        response.getWriter().write(RATE_LIMIT_BODY);
    }

    private static final class WindowBucket {
        private final ArrayDeque<Long> timestamps = new ArrayDeque<>();
        private volatile long lastTouchedNanos;
    }
}
