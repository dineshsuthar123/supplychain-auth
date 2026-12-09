package com.supplychain.productservice.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Lightweight fixed-window guard; use a distributed limiter for multi-instance deployment. */
@Component
public class ApiRateLimitFilter extends OncePerRequestFilter {
    private static final Set<String> AUTH_PATHS = Set.of("/auth/login", "/auth/register", "/auth/refresh");
    private final Cache<String, AtomicLong> requests = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(1)).maximumSize(100_000).build();
    private final int limit;
    private final int authLimit;

    public ApiRateLimitFilter(@Value("${supplyprint.rate-limit.requests-per-minute:120}") int limit,
                              @Value("${supplyprint.rate-limit.auth-requests-per-minute:20}") int authLimit) {
        if (limit <= 0 || authLimit <= 0) throw new IllegalArgumentException("Rate limits must be positive");
        this.limit = limit;
        this.authLimit = authLimit;
    }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return "OPTIONS".equals(request.getMethod())
                || (!path(request).startsWith("/api/") && !isAuthAttempt(request));
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        boolean authAttempt = isAuthAttempt(request);
        // Stable buckets: varying product IDs or unknown paths cannot reset a budget.
        // Use the servlet peer address; arbitrary forwarded headers are not trusted.
        String key = request.getRemoteAddr() + (authAttempt ? ":auth" : ":api");
        long used = requests.get(key, unused -> new AtomicLong()).incrementAndGet();
        if (used > (authAttempt ? authLimit : limit)) {
            response.setStatus(429);
            response.setContentType("application/json");
            response.setHeader("Retry-After", "60");
            response.setHeader("Cache-Control", "no-store");
            response.getWriter().write("{\"error\":\"Rate limit exceeded\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean isAuthAttempt(HttpServletRequest request) {
        return "POST".equals(request.getMethod()) && AUTH_PATHS.contains(path(request));
    }

    private static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }
}
