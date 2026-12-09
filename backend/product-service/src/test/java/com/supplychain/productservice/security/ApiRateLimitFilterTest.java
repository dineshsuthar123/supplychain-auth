package com.supplychain.productservice.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ApiRateLimitFilterTest {
    @Test
    void distinctProductPathsAndForwardedHeadersShareOnePeerBudget() throws Exception {
        ApiRateLimitFilter filter = new ApiRateLimitFilter(2, 2);
        assertThat(call(filter, "GET", "/api/verify/first/log", "192.0.2.1", "1").getStatus()).isEqualTo(204);
        assertThat(call(filter, "GET", "/api/verify/second/log", "192.0.2.1", "2").getStatus()).isEqualTo(204);
        var rejected = call(filter, "GET", "/api/verify/third/log", "192.0.2.1", "3");
        assertThat(rejected.getStatus()).isEqualTo(429);
        assertThat(rejected.getHeader("Retry-After")).isEqualTo("60");
        assertThat(call(filter, "GET", "/api/dashboard", "192.0.2.2", "1").getStatus()).isEqualTo(204);
    }

    @Test
    void expensiveAuthOperationsShareBudgetWithoutPreventingLogout() throws Exception {
        ApiRateLimitFilter filter = new ApiRateLimitFilter(2, 2);
        assertThat(call(filter, "POST", "/auth/login").getStatus()).isEqualTo(204);
        assertThat(call(filter, "POST", "/auth/register").getStatus()).isEqualTo(204);
        assertThat(call(filter, "POST", "/auth/refresh").getStatus()).isEqualTo(429);
        assertThat(call(filter, "POST", "/auth/logout").getStatus()).isEqualTo(204);
        assertThat(call(filter, "GET", "/auth/registration-options").getStatus()).isEqualTo(204);
        assertThat(call(filter, "GET", "/api/dashboard").getStatus()).isEqualTo(204);
    }

    @Test
    void preflightDoesNotConsumeBudgetAndServletContextDoesNotBypassIt() throws Exception {
        ApiRateLimitFilter filter = new ApiRateLimitFilter(1, 1);
        assertThat(call(filter, "OPTIONS", "/api/dashboard").getStatus()).isEqualTo(204);
        assertThat(call(filter, "GET", "/api/dashboard").getStatus()).isEqualTo(204);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/supplyprint/api/dashboard");
        request.setContextPath("/supplyprint");
        request.setRemoteAddr("192.0.2.1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> response.setStatus(204));
        assertThat(response.getStatus()).isEqualTo(429);
    }

    @Test
    void invalidConfigurationFailsAtStartup() {
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiRateLimitFilter(0, 20));
        assertThatIllegalArgumentException().isThrownBy(() -> new ApiRateLimitFilter(120, -1));
    }

    private static MockHttpServletResponse call(ApiRateLimitFilter filter, String method, String path) throws Exception {
        return call(filter, method, path, "192.0.2.1", "untrusted");
    }

    private static MockHttpServletResponse call(ApiRateLimitFilter filter, String method, String path,
                                               String remote, String forwarded) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRemoteAddr(remote);
        request.addHeader("X-Forwarded-For", forwarded);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> response.setStatus(204));
        return response;
    }
}
