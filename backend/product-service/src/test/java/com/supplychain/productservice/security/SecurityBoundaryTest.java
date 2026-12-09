package com.supplychain.productservice.security;

import com.supplychain.productservice.service.JwtService;
import com.supplychain.productservice.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = SecurityBoundaryTest.ProbeController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, ApiRateLimitFilter.class,
        JwtService.class, SecurityBoundaryTest.ProbeController.class, SecurityBoundaryTest.Meters.class})
class SecurityBoundaryTest {
    private static final String SECRET = UUID.randomUUID().toString() + UUID.randomUUID();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("jwt.secret", () -> SECRET);
    }

    @Autowired MockMvc mvc;
    @Autowired JwtService jwt;

    @ParameterizedTest
    @ValueSource(strings = {"USER", "ADMIN"})
    void disabledWalletLegacyAndUnknownRoutesRejectEveryRole(String role) throws Exception {
        String token = token(role);
        for (String path : new String[]{"/auth/siwe/nonce", "/api/products/shared", "/api/v1/verify/shared",
                "/api/realworld/verify/shared", "/api/godmode/stats", "/api/new-unguarded-route"}) {
            mvc.perform(get(path).header("Authorization", token)).andExpect(status().isForbidden());
        }
        mvc.perform(post("/auth/siwe/login").header("Authorization", token)).andExpect(status().isForbidden());
    }

    @Test
    void coreRolePolicyIsPreservedAndTenantContextIsCleared() throws Exception {
        String auditor = token("AUDITOR");
        mvc.perform(get("/api/dashboard").header("Authorization", auditor)).andExpect(status().isOk());
        mvc.perform(post("/api/enroll/image").header("Authorization", auditor)).andExpect(status().isForbidden());
        mvc.perform(post("/api/verify/image").header("Authorization", auditor)).andExpect(status().isForbidden());
        String manufacturer = token("MANUFACTURER");
        mvc.perform(post("/api/enroll/image").header("Authorization", manufacturer)).andExpect(status().isOk());
        mvc.perform(post("/api/verify/image").header("Authorization", manufacturer)).andExpect(status().isOk());
        mvc.perform(post("/api/enroll").header("Authorization", manufacturer)).andExpect(status().isForbidden());
        mvc.perform(post("/api/enroll").header("Authorization", token("ADMIN"))).andExpect(status().isOk());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThatThrownBy(TenantContext::getRequired).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void malformedCredentialsAndRefreshTokensAreUnauthorizedRatherThanServerErrors() throws Exception {
        for (String header : new String[]{"Bearer ", "Bearer broken", "Bearer broken.token.value"}) {
            mvc.perform(get("/api/dashboard").header("Authorization", header)).andExpect(status().isUnauthorized());
        }
        String refresh = jwt.generateRefreshToken(UUID.randomUUID(), UUID.randomUUID());
        mvc.perform(get("/api/dashboard").header("Authorization", "Bearer " + refresh)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/dashboard").header("Authorization", token("UNKNOWN"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/dashboard")).andExpect(status().isUnauthorized());
    }

    private String token(String role) {
        return "Bearer " + jwt.generateAccessToken(UUID.randomUUID(), UUID.randomUUID(), "operator@example.test", role);
    }

    @RestController
    @TestComponent
    static class ProbeController {
        @GetMapping({"/api/dashboard", "/auth/siwe/nonce", "/api/products/shared", "/api/v1/verify/shared",
                "/api/realworld/verify/shared", "/api/godmode/stats", "/api/new-unguarded-route"})
        String get() { return "ok"; }

        @PostMapping({"/api/enroll", "/api/enroll/image", "/api/verify/image", "/auth/siwe/login"})
        String post() { return "ok"; }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Meters {
        @Bean
        MeterRegistry meterRegistry() { return new SimpleMeterRegistry(); }
    }
}
