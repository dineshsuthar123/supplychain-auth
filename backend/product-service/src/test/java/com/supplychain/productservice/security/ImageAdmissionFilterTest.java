package com.supplychain.productservice.security;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;

class ImageAdmissionFilterTest {
    @Test
    void overloadIsRejectedWhileInFlightWorkKeepsItsPermitAndReadPathsRemainAvailable() throws Exception {
        var registry = new SimpleMeterRegistry();
        var filter = new ImageAdmissionFilter(1, registry);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> first = executor.submit(() -> {
                try {
                    filter.doFilter(request(), new MockHttpServletResponse(), (req, res) -> {
                        entered.countDown();
                        try {
                            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test did not release work");
                        } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError(ex); }
                    });
                } catch (Exception ex) { throw new AssertionError(ex); }
            });
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var rejected = new MockHttpServletResponse();
            filter.doFilter(request(), rejected, (req, res) -> { throw new AssertionError("Excess work admitted"); });
            assertThat(rejected.getStatus()).isEqualTo(503);
            assertThat(rejected.getHeader("Retry-After")).isEqualTo("1");
            assertThat(registry.get("image.admission.active").gauge().value()).isEqualTo(1);
            var readExecuted = new AtomicBoolean();
            filter.doFilter(new MockHttpServletRequest("GET", "/api/dashboard"), new MockHttpServletResponse(),
                    (req, res) -> readExecuted.set(true));
            assertThat(readExecuted).isTrue();
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            assertThat(registry.get("image.admission.active").gauge().value()).isZero();
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test
    void failuresAlwaysReturnThePermit() throws Exception {
        var registry = new SimpleMeterRegistry();
        var filter = new ImageAdmissionFilter(1, registry);
        assertThatThrownBy(() -> filter.doFilter(request(), new MockHttpServletResponse(),
                (req, res) -> { throw new IllegalStateException("inference or persistence failure"); }))
                .isInstanceOf(IllegalStateException.class);
        var next = new AtomicBoolean();
        filter.doFilter(request(), new MockHttpServletResponse(), (req, res) -> next.set(true));
        assertThat(next).isTrue();
        assertThat(registry.get("image.admission.active").gauge().value()).isZero();
    }

    private static MockHttpServletRequest request() {
        return new MockHttpServletRequest("POST", "/api/verify/image");
    }
}
