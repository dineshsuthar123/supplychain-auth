package com.supplychain.productservice.integration;

import com.supplychain.productservice.dto.AuthResponse;
import com.supplychain.productservice.dto.RegisterRequest;
import com.supplychain.productservice.repository.UserRepository;
import com.supplychain.productservice.service.AuthService;
import com.supplychain.productservice.service.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

/** Forces actual PostgreSQL lock contention; mocks cannot prove session serialization. */
@DataJpaTest(properties = "spring.jpa.show-sql=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({AuthService.class, JwtService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class AuthConcurrencyIntegrationTest {
    private static final String SECRET = UUID.randomUUID().toString() + UUID.randomUUID();

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("jwt.secret", () -> SECRET);
    }

    @Autowired AuthService auth;
    @Autowired UserRepository users;
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;
    @SpyBean JwtService jwt;

    @Test
    void simultaneousRefreshesOfOneCredentialProduceExactlyOneSuccess() throws Exception {
        AuthResponse initial = register();
        UUID userId = initial.getUser().getId();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Attempt> first;
            Future<Attempt> second;
            // Hold the row before launching both requests. Correct code blocks on
            // the read lock; the previous implementation read stale state and
            // blocked only when updating, allowing both rotations to succeed.
            try (Connection gate = dataSource.getConnection()) {
                gate.setAutoCommit(false);
                try (var statement = gate.prepareStatement("SELECT id FROM users WHERE id = ? FOR UPDATE")) {
                    statement.setObject(1, userId);
                    try (var result = statement.executeQuery()) { assertThat(result.next()).isTrue(); }
                }
                first = pool.submit(() -> refresh(initial.getRefreshToken()));
                second = pool.submit(() -> refresh(initial.getRefreshToken()));
                await().atMost(Duration.ofSeconds(5)).until(() -> waitingForDatabaseLock() >= 2);
                gate.commit();
            }
            List<Attempt> attempts = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(attempts.stream().filter(result -> result.response() != null).count()).isEqualTo(1);
            assertThat(attempts.stream().filter(result -> result.failure() != null).count()).isEqualTo(1);
            RuntimeException failure = attempts.stream().map(Attempt::failure).filter(value -> value != null).findFirst().orElseThrow();
            assertThat(failure).hasMessageContaining("rotated or expired");
            AuthResponse winner = attempts.stream().map(Attempt::response).filter(value -> value != null).findFirst().orElseThrow();
            assertThatThrownBy(() -> auth.refreshToken(initial.getRefreshToken())).hasMessageContaining("rotated or expired");
            assertThat(auth.refreshToken(winner.getRefreshToken()).getUser().getId()).isEqualTo(userId);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void logoutWaitsForInFlightRefreshThenRevokesItsSuccessor() throws Exception {
        AuthResponse initial = register();
        UUID userId = initial.getUser().getId();
        UUID tenantId = initial.getUser().getTenantId();
        CountDownLatch issuing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            issuing.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release refresh issuance");
            return invocation.callRealMethod();
        }).when(jwt).generateRefreshToken(eq(userId), eq(tenantId));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<AuthResponse> rotating = pool.submit(() -> auth.refreshToken(initial.getRefreshToken()));
            assertThat(issuing.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> loggingOut = pool.submit(() -> auth.logout(userId));
            await().atMost(Duration.ofSeconds(3)).until(() -> waitingForDatabaseLock() >= 1);
            assertThat(loggingOut.isDone()).isFalse();
            release.countDown();
            AuthResponse successor = rotating.get(10, TimeUnit.SECONDS);
            loggingOut.get(10, TimeUnit.SECONDS);
            var stored = users.findById(userId).orElseThrow();
            assertThat(stored.getRefreshTokenHash()).isNull();
            assertThat(stored.getRefreshTokenExpiresAt()).isNull();
            assertThatThrownBy(() -> auth.refreshToken(successor.getRefreshToken())).hasMessageContaining("rotated or expired");
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private int waitingForDatabaseLock() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND pid <> pg_backend_pid()
                """, Integer.class);
    }

    private AuthResponse register() {
        RegisterRequest request = new RegisterRequest();
        String username = "race-" + UUID.randomUUID();
        request.setUsername(username);
        request.setEmail(username + "@example.test");
        request.setPassword(UUID.randomUUID().toString());
        return auth.register(request);
    }

    private Attempt refresh(String token) {
        try { return new Attempt(auth.refreshToken(token), null); }
        catch (RuntimeException failure) { return new Attempt(null, failure); }
    }

    private record Attempt(AuthResponse response, RuntimeException failure) { }
}
