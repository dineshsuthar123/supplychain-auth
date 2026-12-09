package com.supplychain.productservice.integration;

import com.supplychain.productservice.blockchain.BlockchainOutboxProcessor;
import com.supplychain.productservice.blockchain.BlockchainService;
import com.supplychain.productservice.repository.BlockchainOutboxRepository;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Real PostgreSQL tests: no in-memory replacement for locking, fencing, or rollback. */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class BlockchainOutboxIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));
    private static final String FEATURE_HASH = "b".repeat(64);
    private static final String TRANSACTION_HASH = "0x" + "a".repeat(64);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", postgres::getJdbcUrl);
        properties.add("spring.datasource.username", postgres::getUsername);
        properties.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired BlockchainOutboxRepository outbox;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    private UUID tenant;
    private BlockchainService blockchain;
    private TransactionTemplate transactions;

    @BeforeEach
    void setUp() {
        tenant = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants(id, name) VALUES (?, ?)", tenant, "outbox-test-" + tenant);
        transactions = new TransactionTemplate(transactionManager);
        blockchain = mock(BlockchainService.class);
        when(blockchain.isBlockchainEnabled()).thenReturn(true);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM blockchain_outbox WHERE tenant_id = ?", tenant);
        jdbc.update("DELETE FROM product_fingerprints WHERE tenant_id = ?", tenant);
        jdbc.update("DELETE FROM tenants WHERE id = ?", tenant);
    }

    @Test
    void twoWorkersPublishOneCommittedClaimAndHoldNoTransactionDuringRpc() throws Exception {
        UUID id = seed("ONE");
        CountDownLatch enteredRpc = new CountDownLatch(1);
        CountDownLatch finishRpc = new CountDownLatch(1);
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(status(id)).isEqualTo("IN_FLIGHT");
            enteredRpc.countDown();
            assertThat(finishRpc.await(10, TimeUnit.SECONDS)).isTrue();
            return receipt();
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> processor().processPending());
            assertThat(enteredRpc.await(10, TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(() -> processor().processPending());
            second.get(5, TimeUnit.SECONDS);
            verify(blockchain, times(1)).registerProductOnChain(anyString(), anyString());
            finishRpc.countDown();
            first.get(10, TimeUnit.SECONDS);
        } finally {
            finishRpc.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(status(id)).isEqualTo("SENT");
        assertThat(jdbc.queryForObject("SELECT transaction_hash FROM product_fingerprints WHERE tenant_id=? AND product_id='ONE'",
                String.class, tenant)).isEqualTo(TRANSACTION_HASH);
    }

    @Test
    void lockedCandidateIsSkippedWithoutBlockingAnotherWorker() throws Exception {
        UUID first = seed("FIRST");
        UUID second = seed("SECOND");
        jdbc.update("UPDATE blockchain_outbox SET created_at = CURRENT_TIMESTAMP - INTERVAL '1 minute' WHERE id=?", first);
        CountDownLatch rowLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var holder = executor.submit(() -> transactions.executeWithoutResult(tx -> {
                assertThat(outbox.lockNextPending(5).get(0).getId()).isEqualTo(first);
                rowLocked.countDown();
                try { assertThat(release.await(10, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IllegalStateException(ex); }
            }));
            assertThat(rowLocked.await(10, TimeUnit.SECONDS)).isTrue();
            var other = executor.submit(() -> transactions.execute(tx -> outbox.lockNextPending(5).get(0).getId()));
            assertThat(other.get(5, TimeUnit.SECONDS)).isEqualTo(second);
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void expiredClaimIsQuarantinedAndLateOwnerCannotConfirm() throws Exception {
        UUID id = seed("EXPIRED");
        UUID owner = claim(id);
        jdbc.update("UPDATE blockchain_outbox SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id=?", id);
        processor().processPending();
        assertThat(status(id)).isEqualTo("RECONCILIATION_REQUIRED");
        Integer completed = transactions.execute(tx -> outbox.completeClaim(id, owner));
        assertThat(completed).isZero();
        verify(blockchain, never()).registerProductOnChain(anyString(), anyString());
    }

    @Test
    void incorrectOwnerCannotCompleteAnActiveClaim() {
        UUID id = seed("FENCED");
        claim(id);
        UUID obsoleteOwner = UUID.randomUUID();
        Integer recorded = transactions.execute(tx -> outbox.recordReceiptEvidence(id, obsoleteOwner, TRANSACTION_HASH, 42L));
        assertThat(recorded).isZero();
        Integer completed = transactions.execute(tx -> outbox.completeClaim(id, obsoleteOwner));
        assertThat(completed).isZero();
        assertThat(status(id)).isEqualTo("IN_FLIGHT");
    }

    @Test
    void lateReceiptAfterExpiryIsRetainedWithoutCompletingOrResending() throws Exception {
        UUID id = seed("LATE-RECEIPT");
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenAnswer(call -> {
            jdbc.update("UPDATE blockchain_outbox SET lease_until=clock_timestamp() - INTERVAL '1 second' WHERE id=?", id);
            var recoveryWorker = processor();
            ReflectionTestUtils.setField(recoveryWorker, "deliveryAuthorized", false);
            recoveryWorker.processPending();
            assertThat(status(id)).isEqualTo("RECONCILIATION_REQUIRED");
            return receipt();
        });
        processor().processPending();
        processor().processPending();
        var row = outbox.findById(id).orElseThrow();
        assertThat(row.getStatus().name()).isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(row.getClaimToken()).isNotNull();
        assertThat(row.getLeaseUntil()).isNull();
        assertThat(row.getObservedTransactionHash()).isEqualTo(TRANSACTION_HASH);
        assertThat(row.getObservedBlockNumber()).isEqualTo(42L);
        assertThat(jdbc.queryForObject("SELECT transaction_hash FROM product_fingerprints WHERE tenant_id=? AND product_id='LATE-RECEIPT'",
                String.class, tenant)).isNull();
        verify(blockchain, times(1)).registerProductOnChain(anyString(), anyString());
    }

    @Test
    void obsoleteOwnerCannotOverwriteReassignedOrCompletedReceiptEvidence() {
        UUID id = seed("REASSIGNED");
        UUID oldOwner = claim(id);
        transactions.executeWithoutResult(tx -> outbox.requireReconciliation(id, oldOwner, "test quarantine"));
        // Simulate an explicitly reviewed operator action. There is no automatic replay endpoint.
        jdbc.update("UPDATE blockchain_outbox SET status='PENDING', claim_token=NULL WHERE id=?", id);
        UUID newOwner = claim(id);
        transactions.executeWithoutResult(tx -> {
            assertThat(outbox.recordReceiptEvidence(id, oldOwner, TRANSACTION_HASH, 42L)).isZero();
            assertThat(outbox.recordReceiptEvidence(id, newOwner, TRANSACTION_HASH, 42L)).isEqualTo(1);
            assertThat(outbox.completeClaim(id, newOwner)).isEqualTo(1);
            assertThat(outbox.confirmMatchingFingerprint(id, 42L, TRANSACTION_HASH)).isEqualTo(1);
        });
        Integer overwritten = transactions.execute(tx -> outbox.recordReceiptEvidence(id, oldOwner, "0x" + "c".repeat(64), 43L));
        assertThat(overwritten).isZero();
        var row = outbox.findById(id).orElseThrow();
        assertThat(row.getStatus().name()).isEqualTo("SENT");
        assertThat(row.getObservedTransactionHash()).isEqualTo(TRANSACTION_HASH);
        assertThat(row.getObservedBlockNumber()).isEqualTo(42L);
    }

    @Test
    void claimLeaseAndRetryDeadlineRemainAbsoluteAcrossSessionTimeZones() {
        UUID id = seed("TIME-ZONES");
        UUID firstOwner = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL TIME ZONE 'Asia/Kolkata'");
            assertThat(outbox.lockNextPending(5).get(0).getId()).isEqualTo(id);
            assertThat(outbox.claim(id, firstOwner, 120)).isEqualTo(1);
        });

        java.time.Instant lease = transactions.execute(tx -> {
            jdbc.execute("SET LOCAL TIME ZONE 'UTC'");
            assertThat(jdbc.queryForObject("SELECT EXTRACT(EPOCH FROM lease_until - clock_timestamp()) FROM blockchain_outbox WHERE id=?",
                    Double.class, id)).isPositive().isLessThanOrEqualTo(120.0);
            assertThat(outbox.quarantineExpiredClaims(1)).isZero();
            return outbox.findById(id).orElseThrow().getLeaseUntil();
        });
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL TIME ZONE 'America/New_York'");
            assertThat(outbox.findById(id).orElseThrow().getLeaseUntil()).isEqualTo(lease);
            assertThat(outbox.deferUnattemptedClaim(id, firstOwner, 5, 60)).isEqualTo(1);
        });
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL TIME ZONE 'Asia/Kolkata'");
            assertThat(outbox.lockNextPending(5)).isEmpty();
            assertThat(jdbc.queryForObject("SELECT EXTRACT(EPOCH FROM next_attempt_at - clock_timestamp()) FROM blockchain_outbox WHERE id=?",
                    Double.class, id)).isPositive().isLessThanOrEqualTo(60.0);
            jdbc.update("UPDATE blockchain_outbox SET next_attempt_at=clock_timestamp() - INTERVAL '1 second' WHERE id=?", id);
        });

        UUID nextOwner = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL TIME ZONE 'America/New_York'");
            assertThat(outbox.lockNextPending(5).get(0).getId()).isEqualTo(id);
            assertThat(outbox.claim(id, nextOwner, 120)).isEqualTo(1);
        });
        transactions.executeWithoutResult(tx -> {
            jdbc.execute("SET LOCAL TIME ZONE 'Asia/Kolkata'");
            assertThat(outbox.quarantineExpiredClaims(1)).isZero();
            assertThat(outbox.completeClaim(id, nextOwner)).isEqualTo(1);
            assertThat(outbox.confirmMatchingFingerprint(id, 42L, TRANSACTION_HASH)).isEqualTo(1);
        });
        assertThat(status(id)).isEqualTo("SENT");
    }

    @Test
    void failedCompletionTransactionRollsBackBothSentAndFingerprintEvidence() {
        UUID id = seed("ROLLBACK");
        UUID owner = claim(id);
        assertThatThrownBy(() -> transactions.executeWithoutResult(tx -> {
            assertThat(outbox.completeClaim(id, owner)).isEqualTo(1);
            assertThat(outbox.confirmMatchingFingerprint(id, 42L, TRANSACTION_HASH)).isEqualTo(1);
            throw new IllegalStateException("injected local commit failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(status(id)).isEqualTo("IN_FLIGHT");
        assertThat(jdbc.queryForObject("SELECT transaction_hash FROM product_fingerprints WHERE tenant_id=? AND product_id='ROLLBACK'",
                String.class, tenant)).isNull();
    }

    @Test
    void acceptedRemoteWriteWithLostReplyIsNeverAutomaticallyResent() throws Exception {
        UUID id = seed("UNCERTAIN");
        AtomicInteger acceptedWrites = new AtomicInteger();
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenAnswer(call -> {
            acceptedWrites.incrementAndGet();
            throw new IOException("receipt connection lost after acceptance");
        });
        processor().processPending();
        processor().processPending();
        assertThat(status(id)).isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(acceptedWrites).hasValue(1);
    }

    @Test
    void confirmationCannotAttachReceiptToDifferentFingerprintHash() throws Exception {
        UUID id = seed("CHANGED");
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenAnswer(call -> {
            jdbc.update("UPDATE product_fingerprints SET feature_hash=? WHERE tenant_id=? AND product_id='CHANGED'", "c".repeat(64), tenant);
            return receipt();
        });
        processor().processPending();
        assertThat(status(id)).isEqualTo("RECONCILIATION_REQUIRED");
        assertThat(jdbc.queryForObject("SELECT transaction_hash FROM product_fingerprints WHERE tenant_id=? AND product_id='CHANGED'",
                String.class, tenant)).isNull();
    }

    @Test
    void circuitDenialPersistsDelayAndEventuallyBecomesExplicitFailure() throws Exception {
        UUID id = seed("DENIED");
        var breaker = CircuitBreaker.ofDefaults("test");
        when(blockchain.registerProductOnChain(anyString(), anyString()))
                .thenThrow(CallNotPermittedException.createCallNotPermittedException(breaker));
        processor().processPending();
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT next_attempt_at > CURRENT_TIMESTAMP FROM blockchain_outbox WHERE id=?",
                Boolean.class, id)).isTrue();
        processor().processPending();
        verify(blockchain, times(1)).registerProductOnChain(anyString(), anyString());
        jdbc.update("UPDATE blockchain_outbox SET attempts=4, next_attempt_at=CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id=?", id);
        processor().processPending();
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT processed_at IS NOT NULL FROM blockchain_outbox WHERE id=?", Boolean.class, id)).isTrue();
    }

    @Test
    void exhaustedPendingIsVisibleAsReconciliationInsteadOfSilentlyStuck() {
        UUID id = seed("EXHAUSTED");
        jdbc.update("UPDATE blockchain_outbox SET attempts=5 WHERE id=?", id);
        processor().processPending();
        assertThat(status(id)).isEqualTo("RECONCILIATION_REQUIRED");
    }

    @Test
    void migrationQuarantinesAllLegacyUncertainRowsAndPreservesSentEvidence() {
        String schema = "migration_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            String schemaUrl = postgres.getJdbcUrl() + (postgres.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema;
            var dataSource = new DriverManagerDataSource(schemaUrl, postgres.getUsername(), postgres.getPassword());
            var migrationDb = new JdbcTemplate(dataSource);
            migrationDb.execute("""
                    CREATE TABLE blockchain_outbox (id UUID PRIMARY KEY, status VARCHAR(20) NOT NULL,
                        attempts INT NOT NULL DEFAULT 0, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        processed_at TIMESTAMP, last_error TEXT)
                    """);
            for (String status : List.of("PENDING", "FAILED", "SENT")) {
                migrationDb.update("INSERT INTO blockchain_outbox(id,status) VALUES (?,?)", UUID.randomUUID(), status);
            }
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V10__durable_outbox_claims.sql")).execute(dataSource);
            assertThat(migrationDb.queryForObject("SELECT count(*) FROM blockchain_outbox WHERE status='RECONCILIATION_REQUIRED'", Integer.class)).isEqualTo(2);
            assertThat(migrationDb.queryForObject("SELECT count(*) FROM blockchain_outbox WHERE status='SENT'", Integer.class)).isEqualTo(1);
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private BlockchainOutboxProcessor processor() {
        var worker = new BlockchainOutboxProcessor(outbox, blockchain, new SimpleMeterRegistry(), transactionManager);
        ReflectionTestUtils.setField(worker, "deliveryAuthorized", true);
        ReflectionTestUtils.setField(worker, "batchSize", 1);
        return worker;
    }

    private UUID seed(String product) {
        UUID id = UUID.randomUUID();
        String vector = "[" + String.join(",", java.util.Collections.nCopies(128, "0.125")) + "]";
        jdbc.update("INSERT INTO product_fingerprints(id,tenant_id,product_id,feature_hash,embedding) VALUES (?,?,?,?,CAST(? AS vector))",
                UUID.randomUUID(), tenant, product, FEATURE_HASH, vector);
        jdbc.update("INSERT INTO blockchain_outbox(id,tenant_id,product_id,feature_hash) VALUES (?,?,?,?)", id, tenant, product, FEATURE_HASH);
        return id;
    }

    private UUID claim(UUID id) {
        UUID token = UUID.randomUUID();
        transactions.executeWithoutResult(tx -> {
            assertThat(outbox.lockNextPending(5).get(0).getId()).isEqualTo(id);
            assertThat(outbox.claim(id, token, 120)).isEqualTo(1);
        });
        return token;
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM blockchain_outbox WHERE id=?", String.class, id);
    }

    private static TransactionReceipt receipt() {
        var receipt = new TransactionReceipt();
        receipt.setStatus("0x1");
        receipt.setTransactionHash(TRANSACTION_HASH);
        receipt.setBlockNumber("0x2a");
        return receipt;
    }
}
