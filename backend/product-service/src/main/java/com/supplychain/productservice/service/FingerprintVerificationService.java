package com.supplychain.productservice.service;

import com.supplychain.productservice.blockchain.BlockchainService;
import com.supplychain.productservice.dto.VerifyRequest;
import com.supplychain.productservice.dto.VerifyResponse;
import com.supplychain.productservice.dto.VerifyResponse.Decision;
import com.supplychain.productservice.entity.VerificationEvent;
import com.supplychain.productservice.repository.ProductFingerprintRepository;
import com.supplychain.productservice.repository.VerificationEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import jakarta.annotation.PostConstruct;

import java.util.List;
import java.util.UUID;
import com.supplychain.productservice.tenant.TenantContext;

/**
 * Database-backed product verification. The normal request path reads the
 * persisted attestation state instead of synchronously waiting on a public
 * blockchain RPC. Ledger reconciliation remains asynchronous through the
 * transactional outbox; an optional strict mode is available for exceptional
 * workflows that require a live RPC response.
 */
@Service
public class FingerprintVerificationService {
    @Value("${supplyprint.verify.similarity-threshold:0.85}")
    private double similarityThreshold;

    @Value("${supplyprint.verify.require-blockchain:false}")
    private boolean requireLiveBlockchain;

    private final ProductFingerprintRepository fingerprintRepo;
    private final VerificationEventRepository verificationEventRepo;
    private final BlockchainService blockchainService;
    private final Counter verifyCounter;
    private final Timer vectorSearchTimer;
    private final Timer auditWriteTimer;
    private final Timer totalTimer;
    private final MeterRegistry meterRegistry;

    public FingerprintVerificationService(ProductFingerprintRepository fingerprintRepo,
                                          VerificationEventRepository verificationEventRepo,
                                          BlockchainService blockchainService,
                                          MeterRegistry meterRegistry) {
        this.fingerprintRepo = fingerprintRepo;
        this.verificationEventRepo = verificationEventRepo;
        this.blockchainService = blockchainService;
        this.meterRegistry = meterRegistry;
        this.verifyCounter = Counter.builder("supplyprint.verifications.total")
                .description("Total fingerprint verification attempts").register(meterRegistry);
        this.vectorSearchTimer = Timer.builder("verification.db.lookup.duration")
                .description("PostgreSQL pgvector similarity query latency").register(meterRegistry);
        this.auditWriteTimer = Timer.builder("verification.audit.write.duration").register(meterRegistry);
        this.totalTimer = Timer.builder("verification.total.duration").register(meterRegistry);
    }

    @PostConstruct
    void validateConfiguration() {
        if (!Double.isFinite(similarityThreshold) || similarityThreshold < -1 || similarityThreshold > 1) {
            throw new IllegalStateException("Similarity threshold must be finite and between -1 and 1");
        }
    }

    @Transactional(timeout = 10)
    public VerifyResponse verify(VerifyRequest request) {
        Timer.Sample total = Timer.start(meterRegistry);
        try {
            UUID tenantId = TenantContext.getRequired();
            EmbeddingValidator.validateProductId(request.productId());
            verifyCounter.increment();
            VerifyResponse response = evaluate(tenantId, request);
            return persist(tenantId, request.productId(), response);
        } finally {
            total.stop(totalTimer);
        }
    }

    private VerifyResponse evaluate(UUID tenantId, VerifyRequest request) {
        String vector = EmbeddingValidator.toPgVectorLiteral(EmbeddingValidator.toFloatArray(request.embedding()));
        List<Object[]> rows = vectorSearchTimer.record(() ->
                fingerprintRepo.findVerificationCandidate(tenantId, request.productId(), vector));
        if (rows == null || rows.isEmpty()) return VerifyResponse.notFound();

        Object[] row = rows.get(0);
        if (!(row[3] instanceof Number score) || !Double.isFinite(score.doubleValue())
                || score.doubleValue() < -1.000001 || score.doubleValue() > 1.000001) {
            return new VerifyResponse(Decision.INVALID_EVIDENCE, null, false, null, null,
                    "Stored fingerprint produced an invalid similarity; inspection requires review");
        }
        double similarity = Math.max(-1, Math.min(1, score.doubleValue()));
        if (similarity < similarityThreshold) return VerifyResponse.belowThreshold(similarity);

        String featureHash = (String) row[0];
        String transactionHash = (String) row[1];
        Long blockNumber = row[2] == null ? null : ((Number) row[2]).longValue();
        boolean persistedAttestation = transactionHash != null && blockNumber != null;

        if (!requireLiveBlockchain) {
            String warning = persistedAttestation ? null : "Database identity match succeeded. Ledger attestation is unconfirmed.";
            return new VerifyResponse(Decision.MATCH, similarity, persistedAttestation, transactionHash, blockNumber, warning);
        }
        try {
            if (!blockchainService.verifyOnChain(request.productId(), featureHash)) {
                return new VerifyResponse(Decision.LEDGER_MISMATCH, similarity, false, null, null, "Ledger hash mismatch");
            }
            return new VerifyResponse(Decision.MATCH, similarity, true, transactionHash, blockNumber, null);
        } catch (Exception ignored) {
            return new VerifyResponse(Decision.LEDGER_UNAVAILABLE, similarity, false, transactionHash, blockNumber,
                    "Required live ledger check unavailable; any receipt shown is historical evidence only");
        }
    }

    private VerifyResponse persist(UUID tenantId, String productId, VerifyResponse response) {
        VerificationEvent event = auditWriteTimer.record(() ->
                verificationEventRepo.save(new VerificationEvent(tenantId, productId, response)));
        CommittedMetrics.afterCommit(() -> meterRegistry.counter("verification.result.count", "result",
                response.verified() ? "verified" : "rejected").increment());
        return event.toResponse();
    }
}
