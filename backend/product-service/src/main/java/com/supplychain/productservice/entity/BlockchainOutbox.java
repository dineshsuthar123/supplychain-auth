package com.supplychain.productservice.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Durable intent to publish a fingerprint, with explicit uncertain outcomes.
 *
 * A record is inserted in the same DB transaction as ProductFingerprint.
 * A background scheduler ({@link com.supplychain.productservice.blockchain.BlockchainOutboxProcessor})
 * claims PENDING records before calling the ledger outside a DB transaction.
 * An uncertain external effect is held for reconciliation, never blindly replayed.
 */
@Entity
@Table(name = "blockchain_outbox")
public class BlockchainOutbox {

    public enum Status { PENDING, IN_FLIGHT, SENT, FAILED, RECONCILIATION_REQUIRED }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "tenant_id", nullable = false)
    private UUID tenantId;

    @Column(name = "product_id", nullable = false)
    private String productId;

    @Column(name = "feature_hash", nullable = false, length = 64)
    private String featureHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private Status status = Status.PENDING;

    @Column(name = "attempts", nullable = false)
    private int attempts = 0;

    @Column(name = "last_error", columnDefinition = "text")
    private String lastError;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "processed_at")
    private LocalDateTime processedAt;

    @Column(name = "next_attempt_at", nullable = false, insertable = false, updatable = false)
    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    private Instant nextAttemptAt;

    @Column(name = "claim_token")
    private UUID claimToken;

    @Column(name = "lease_until")
    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    private Instant leaseUntil;

    @Column(name = "observed_transaction_hash", length = 66)
    private String observedTransactionHash;

    @Column(name = "observed_block_number")
    private Long observedBlockNumber;

    // ── Constructors ──────────────────────────────────────────────────────────

    public BlockchainOutbox() {}

    public BlockchainOutbox(UUID tenantId, String productId, String featureHash) {
        this.tenantId = tenantId;
        this.productId = productId;
        this.featureHash = featureHash;
    }

    // ── Getters / Setters ─────────────────────────────────────────────────────

    public UUID getId() { return id; }
    public UUID getTenantId() { return tenantId; }

    public String getProductId() { return productId; }
    public void setProductId(String productId) { this.productId = productId; }

    public String getFeatureHash() { return featureHash; }
    public void setFeatureHash(String featureHash) { this.featureHash = featureHash; }

    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }

    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }

    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }

    public LocalDateTime getCreatedAt() { return createdAt; }

    public LocalDateTime getProcessedAt() { return processedAt; }
    public void setProcessedAt(LocalDateTime processedAt) { this.processedAt = processedAt; }

    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public UUID getClaimToken() { return claimToken; }
    public Instant getLeaseUntil() { return leaseUntil; }
    public String getObservedTransactionHash() { return observedTransactionHash; }
    public Long getObservedBlockNumber() { return observedBlockNumber; }
}
