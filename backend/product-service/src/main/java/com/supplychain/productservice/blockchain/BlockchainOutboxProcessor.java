package com.supplychain.productservice.blockchain;

import com.supplychain.productservice.entity.BlockchainOutbox;
import com.supplychain.productservice.repository.BlockchainOutboxRepository;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

import java.math.BigInteger;
import java.util.UUID;

/**
 * Durable, bounded ledger dispatch with short database transactions and fenced ownership.
 *
 * A database transaction cannot atomically commit a remote ledger effect. Once a write
 * may have been attempted, an unknown result is quarantined for reconciliation instead
 * of automatically resent. A lost lease is also an uncertain result, even if the worker
 * died before sending. This deliberately favors avoiding duplicate effects over delivery
 * availability. End-to-end exactly-once delivery is not claimed.
 */
@Component
public class BlockchainOutboxProcessor {
    private static final Logger log = LoggerFactory.getLogger(BlockchainOutboxProcessor.class);
    private final BlockchainOutboxRepository outboxRepo;
    private final BlockchainService blockchainService;
    private final TransactionTemplate transactions;
    private final Counter errorCounter;
    private final Counter staleCompletionCounter;
    private final Timer dispatchTimer;

    @Value("${supplyprint.outbox.delivery-authorized:false}")
    private boolean deliveryAuthorized;
    @Value("${supplyprint.outbox.batch-size:10}")
    private int batchSize = 10;
    @Value("${supplyprint.outbox.lease-seconds:120}")
    private int leaseSeconds = 120;
    @Value("${supplyprint.outbox.retry-delay-seconds:60}")
    private int retryDelaySeconds = 60;
    @Value("${supplyprint.outbox.max-attempts:5}")
    private int maxAttempts = 5;

    public BlockchainOutboxProcessor(BlockchainOutboxRepository outboxRepo,
                                     BlockchainService blockchainService,
                                     MeterRegistry meterRegistry,
                                     PlatformTransactionManager transactionManager) {
        this.outboxRepo = outboxRepo;
        this.blockchainService = blockchainService;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.errorCounter = meterRegistry.counter("supplyprint.blockchain_errors.total");
        this.staleCompletionCounter = meterRegistry.counter("blockchain.outbox.stale.completions");
        this.dispatchTimer = Timer.builder("blockchain.outbox.dispatch.duration").register(meterRegistry);
        Gauge.builder("blockchain.outbox.pending.count", outboxRepo,
                repo -> repo.countByStatus(BlockchainOutbox.Status.PENDING)).register(meterRegistry);
        Gauge.builder("blockchain.outbox.reconciliation.count", outboxRepo,
                repo -> repo.countByStatus(BlockchainOutbox.Status.RECONCILIATION_REQUIRED)).register(meterRegistry);
    }

    @PostConstruct
    void validateConfiguration() {
        if (batchSize < 1 || batchSize > 1000 || leaseSeconds < 1 || leaseSeconds > 3600
                || retryDelaySeconds < 1 || retryDelaySeconds > 86400
                || maxAttempts < 1 || maxAttempts > 100) {
            throw new IllegalArgumentException("Invalid outbox batch, lease, retry delay, or attempt limit");
        }
        if (!deliveryAuthorized) {
            log.info("Ledger delivery gated off; contract authorization, tenant identity and reconciliation require review");
        }
    }

    @Scheduled(fixedDelayString = "${supplyprint.outbox.interval-ms:10000}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void processPending() {
        Timer.Sample dispatch = Timer.start();
        try {
            transactions.executeWithoutResult(status -> {
                outboxRepo.quarantineExpiredClaims(batchSize);
                outboxRepo.quarantineExhaustedPending(maxAttempts, batchSize);
            });
            if (!deliveryAuthorized || !blockchainService.isBlockchainEnabled()) return;

            for (int processed = 0; processed < batchSize && !Thread.currentThread().isInterrupted(); processed++) {
                Claim claim = transactions.execute(status -> {
                    var candidates = outboxRepo.lockNextPending(maxAttempts);
                    if (candidates.isEmpty()) return null;
                    BlockchainOutbox row = candidates.get(0);
                    Claim owner = new Claim(row.getId(), UUID.randomUUID(), row.getProductId(), row.getFeatureHash());
                    if (outboxRepo.claim(owner.id(), owner.token(), leaseSeconds) != 1) {
                        throw new IllegalStateException("Locked outbox record could not be claimed");
                    }
                    return owner;
                });
                if (claim == null) break;
                publish(claim);
            }
        } finally {
            dispatch.stop(dispatchTimer);
        }
    }

    private void publish(Claim claim) {
        TransactionReceipt receipt;
        try {
            // The claim transaction has committed before the external call begins.
            receipt = blockchainService.registerProductOnChain(claim.productId(), claim.featureHash());
        } catch (CallNotPermittedException notInvoked) {
            transactions.executeWithoutResult(status -> outboxRepo.deferUnattemptedClaim(
                    claim.id(), claim.token(), maxAttempts, retryDelaySeconds));
            return;
        } catch (Exception unknownOutcome) {
            if (unknownOutcome instanceof InterruptedException) Thread.currentThread().interrupt();
            quarantine(claim, "Ledger submission outcome unknown (" + unknownOutcome.getClass().getSimpleName() + ")");
            return;
        }

        if (!validReceipt(receipt)) {
            quarantine(claim, "Missing, failed or malformed ledger receipt; reconcile the external effect");
            return;
        }

        try {
            Integer evidenceRecorded = transactions.execute(status -> outboxRepo.recordReceiptEvidence(
                    claim.id(), claim.token(), receipt.getTransactionHash(), receipt.getBlockNumber().longValueExact()));
            if (!Integer.valueOf(1).equals(evidenceRecorded)) {
                staleCompletionCounter.increment();
                log.warn("Rejected receipt from obsolete outbox owner {}: transaction {}", claim.id(), receipt.getTransactionHash());
                return;
            }
            Boolean completed = transactions.execute(status -> {
                if (outboxRepo.completeClaim(claim.id(), claim.token()) != 1) return false;
                if (outboxRepo.confirmMatchingFingerprint(claim.id(), receipt.getBlockNumber().longValueExact(),
                        receipt.getTransactionHash()) != 1) {
                    // Roll back SENT too. It is never valid without the matching fingerprint update.
                    throw new IllegalStateException("Confirmed receipt has no matching fingerprint");
                }
                return true;
            });
            if (!Boolean.TRUE.equals(completed)) {
                staleCompletionCounter.increment();
                log.warn("Rejected stale ledger completion for outbox {}", claim.id());
                quarantine(claim, "Receipt arrived after ownership expired; reconcile transaction " + receipt.getTransactionHash());
            }
        } catch (RuntimeException databaseFailure) {
            quarantine(claim, "Ledger receipt obtained but local completion failed; reconcile transaction " + receipt.getTransactionHash());
        }
    }

    private void quarantine(Claim claim, String reason) {
        errorCounter.increment();
        log.warn("Outbox {} requires reconciliation: {}", claim.id(), reason);
        // If persistence is unavailable, the committed IN_FLIGHT claim remains and expiry
        // moves it into reconciliation on the next healthy worker cycle. It is never requeued.
        transactions.executeWithoutResult(status -> outboxRepo.requireReconciliation(claim.id(), claim.token(), reason));
    }

    static boolean validReceipt(TransactionReceipt receipt) {
        if (receipt == null || !"0x1".equals(receipt.getStatus())) return false;
        String hash = receipt.getTransactionHash();
        if (hash == null || !hash.matches("0x[0-9a-fA-F]{64}")) return false;
        try {
            BigInteger block = receipt.getBlockNumber();
            return block != null && block.signum() >= 0 && block.bitLength() < 64;
        } catch (RuntimeException malformedBlock) {
            return false;
        }
    }

    private record Claim(UUID id, UUID token, String productId, String featureHash) { }
}
