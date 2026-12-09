package com.supplychain.productservice.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.supplychain.productservice.dto.EnrollRequest;
import com.supplychain.productservice.repository.BlockchainOutboxRepository;
import com.supplychain.productservice.repository.VerificationEventRepository;
import com.supplychain.productservice.service.FingerprintEnrollmentService;
import com.supplychain.productservice.service.JwtService;
import com.supplychain.productservice.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.ArrayList;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class EnrollmentConcurrencyIntegrationTest {
    private static final String TEST_SECRET = UUID.randomUUID().toString() + UUID.randomUUID();
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("jwt.secret", () -> TEST_SECRET);
        registry.add("blockchain.enabled", () -> false);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JwtService jwt;
    @Autowired JdbcTemplate jdbc;
    @Autowired FingerprintEnrollmentService enrollments;
    @Autowired PlatformTransactionManager manager;
    @Autowired MeterRegistry metrics;
    @SpyBean BlockchainOutboxRepository outboxes;
    @SpyBean VerificationEventRepository auditEvents;

    @Test
    void concurrentEnrollmentHasExactlyOneWinnerAndTenantIsolationSurvivesTheRace() throws Exception {
        UUID tenant = tenant();
        String product = "RACE-" + UUID.randomUUID();
        String authorization = token(tenant);
        String request = json.writeValueAsString(new EnrollRequest(product, null, Collections.nCopies(128, 0.125)));
        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(8);
        try {
            var replies = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 8; i++) replies.add(workers.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("Start gate timed out");
                return mvc.perform(post("/api/enroll").header("Authorization", authorization)
                        .contentType(MediaType.APPLICATION_JSON).content(request)).andReturn().getResponse().getStatus();
            }));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var statuses = new ArrayList<Integer>();
            for (var reply : replies) statuses.add(reply.get(15, TimeUnit.SECONDS));
            assertThat(statuses).containsOnly(202, 409);
            assertThat(statuses.stream().filter(code -> code == 202).count()).isEqualTo(1);
            assertRows(tenant, product, 1, 1);
            UUID otherTenant = tenant();
            mvc.perform(post("/api/enroll").header("Authorization", token(otherTenant))
                    .contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isAccepted());
            assertRows(otherTenant, product, 1, 1);
        } finally { start.countDown(); workers.shutdownNow(); }
    }

    @Test
    void outboxWriteFailureCannotLeaveAnAcknowledgedFingerprint() throws Exception {
        UUID tenant = tenant();
        String product = "OUTBOX-FAIL-" + UUID.randomUUID();
        doThrow(new DataIntegrityViolationException("Injected outbox persistence failure")).when(outboxes).save(any());
        mvc.perform(post("/api/enroll").header("Authorization", token(tenant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(new EnrollRequest(product, null, Collections.nCopies(128, 0.125)))))
                .andExpect(status().isServiceUnavailable());
        assertRows(tenant, product, 0, 0);
    }

    @Test
    void lateTransactionRollbackDoesNotIncrementCommittedEnrollmentCounter() {
        UUID tenant = tenant();
        String product = "ROLLBACK-" + UUID.randomUUID();
        double before = metrics.get("supplyprint.enrollments.total").counter().count();
        TenantContext.set(tenant);
        try {
            new TransactionTemplate(manager).executeWithoutResult(transaction -> {
                enrollments.enroll(new EnrollRequest(product, null, Collections.nCopies(128, 0.125)));
                transaction.setRollbackOnly();
            });
        } finally { TenantContext.clear(); }
        assertRows(tenant, product, 0, 0);
        assertThat(metrics.get("supplyprint.enrollments.total").counter().count()).isEqualTo(before);
    }

    @Test
    void auditWriteFailureCannotReturnASuccessfulVerification() throws Exception {
        UUID tenant = tenant();
        String product = "AUDIT-FAIL-" + UUID.randomUUID();
        String authorization = token(tenant);
        String body = json.writeValueAsString(new EnrollRequest(product, null, Collections.nCopies(128, 0.125)));
        mvc.perform(post("/api/enroll").header("Authorization", authorization)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isAccepted());
        doThrow(new DataIntegrityViolationException("Injected audit persistence failure")).when(auditEvents).save(any());
        mvc.perform(post("/api/verify").header("Authorization", authorization)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM verification_events WHERE tenant_id=? AND product_id=?",
                Integer.class, tenant, product)).isZero();
    }

    private UUID tenant() {
        UUID tenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants(id,name) VALUES (?,?)", tenant, tenant.toString());
        return tenant;
    }
    private String token(UUID tenant) {
        return "Bearer " + jwt.generateAccessToken(UUID.randomUUID(), tenant, "fixture@example.test", "ADMIN");
    }
    private void assertRows(UUID tenant, String product, int fingerprints, int pending) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_fingerprints WHERE tenant_id=? AND product_id=?",
                Integer.class, tenant, product)).isEqualTo(fingerprints);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM blockchain_outbox WHERE tenant_id=? AND product_id=?",
                Integer.class, tenant, product)).isEqualTo(pending);
    }
}
