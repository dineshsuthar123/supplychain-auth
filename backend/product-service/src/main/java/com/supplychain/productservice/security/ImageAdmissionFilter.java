package com.supplychain.productservice.security;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.Semaphore;

/** Nonblocking admission before multipart parsing, decode, inference and database work. */
@Component
@Order(SecurityProperties.DEFAULT_FILTER_ORDER + 10)
public class ImageAdmissionFilter extends OncePerRequestFilter {
    private final Semaphore permits;
    private final Counter rejected;

    public ImageAdmissionFilter(@Value("${supplyprint.image.max-concurrent:4}") int limit,
                                MeterRegistry registry) {
        if (limit < 1 || limit > 64) throw new IllegalArgumentException("Image concurrency must be between 1 and 64");
        permits = new Semaphore(limit);
        rejected = Counter.builder("image.admission.rejected").register(registry);
        Gauge.builder("image.admission.active", permits, value -> limit - value.availablePermits()).register(registry);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!"POST".equals(request.getMethod())) return true;
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.equals("/api/enroll/image") && !path.equals("/api/verify/image");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!permits.tryAcquire()) {
            rejected.increment();
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setHeader("Retry-After", "1");
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"Image processing is at capacity\",\"code\":\"IMAGE_CAPACITY_EXCEEDED\"}");
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            // Do not release capacity on a wrapper timeout while native inference still runs.
            permits.release();
        }
    }
}
