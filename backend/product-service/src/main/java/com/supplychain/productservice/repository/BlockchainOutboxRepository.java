package com.supplychain.productservice.repository;

import com.supplychain.productservice.entity.BlockchainOutbox;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface BlockchainOutboxRepository extends JpaRepository<BlockchainOutbox, UUID> {
    long countByStatus(BlockchainOutbox.Status status);

    /** Must be called in the same short transaction as claim(). Never hold this lock during RPC. */
    @Query(value = """
            SELECT * FROM blockchain_outbox
            WHERE status = 'PENDING' AND attempts < :maxAttempts
              AND next_attempt_at <= clock_timestamp()
            ORDER BY created_at, id
            LIMIT 1 FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<BlockchainOutbox> lockNextPending(@Param("maxAttempts") int maxAttempts);

    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE blockchain_outbox
            SET status = 'IN_FLIGHT', claim_token = :token,
                lease_until = clock_timestamp() + (:leaseSeconds * INTERVAL '1 second'),
                attempts = attempts + 1, last_error = NULL
            WHERE id = :id AND status = 'PENDING'
            """, nativeQuery = true)
    int claim(@Param("id") UUID id, @Param("token") UUID token, @Param("leaseSeconds") int leaseSeconds);

    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE blockchain_outbox
            SET status = 'RECONCILIATION_REQUIRED', processed_at = clock_timestamp(),
                lease_until = NULL,
                last_error = 'Claim lease expired; external outcome unknown; manual reconciliation required'
            WHERE id IN (SELECT id FROM blockchain_outbox
                WHERE status = 'IN_FLIGHT' AND lease_until <= clock_timestamp()
                ORDER BY lease_until, id LIMIT :batchSize FOR UPDATE SKIP LOCKED)
            """, nativeQuery = true)
    int quarantineExpiredClaims(@Param("batchSize") int batchSize);

    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE blockchain_outbox
            SET status = 'RECONCILIATION_REQUIRED', processed_at = clock_timestamp(),
                last_error = 'Pending retry budget exhausted; inspect prior delivery evidence before any replay'
            WHERE id IN (SELECT id FROM blockchain_outbox
                WHERE status = 'PENDING' AND attempts >= :maxAttempts
                ORDER BY created_at, id LIMIT :batchSize FOR UPDATE SKIP LOCKED)
            """, nativeQuery = true)
    int quarantineExhaustedPending(@Param("maxAttempts") int maxAttempts, @Param("batchSize") int batchSize);

    /** Evidence may arrive after expiry, but only this claim's owner can append it. */
    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE blockchain_outbox
            SET observed_transaction_hash = :transactionHash, observed_block_number = :blockNumber
            WHERE id = :id AND claim_token = :token
              AND status IN ('IN_FLIGHT', 'RECONCILIATION_REQUIRED')
              AND (observed_transaction_hash IS NULL OR observed_transaction_hash = :transactionHash)
              AND (observed_block_number IS NULL OR observed_block_number = :blockNumber)
            """, nativeQuery = true)
    int recordReceiptEvidence(@Param("id") UUID id, @Param("token") UUID token,
                              @Param("transactionHash") String transactionHash, @Param("blockNumber") long blockNumber);

    /** Only a matching, unexpired owner can confirm. Fingerprint update must be in this transaction. */
    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE blockchain_outbox
            SET status = 'SENT', processed_at = clock_timestamp(),
                claim_token = NULL, lease_until = NULL, last_error = NULL
            WHERE id = :id AND status = 'IN_FLIGHT' AND claim_token = :token
              AND lease_until > clock_timestamp()
            """, nativeQuery = true)
    int completeClaim(@Param("id") UUID id, @Param("token") UUID token);

    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE product_fingerprints pf
            SET block_number = :blockNumber, transaction_hash = :transactionHash
            FROM blockchain_outbox bo
            WHERE bo.id = :outboxId AND bo.status = 'SENT'
              AND pf.tenant_id = bo.tenant_id AND pf.product_id = bo.product_id
              AND pf.feature_hash = bo.feature_hash
            """, nativeQuery = true)
    int confirmMatchingFingerprint(@Param("outboxId") UUID outboxId,
                                   @Param("blockNumber") long blockNumber,
                                   @Param("transactionHash") String transactionHash);

    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE blockchain_outbox
            SET status = 'RECONCILIATION_REQUIRED', processed_at = clock_timestamp(),
                lease_until = NULL, last_error = :reason
            WHERE id = :id AND status = 'IN_FLIGHT' AND claim_token = :token
            """, nativeQuery = true)
    int requireReconciliation(@Param("id") UUID id, @Param("token") UUID token,
                              @Param("reason") String reason);

    /** Safe retry only when the circuit breaker refused invocation before an external write. */
    @Modifying(clearAutomatically = true)
    @Query(value = """
            UPDATE blockchain_outbox
            SET status = CASE WHEN attempts >= :maxAttempts THEN 'FAILED' ELSE 'PENDING' END,
                next_attempt_at = clock_timestamp() + (:delaySeconds * INTERVAL '1 second'),
                processed_at = CASE WHEN attempts >= :maxAttempts THEN clock_timestamp() ELSE NULL END,
                claim_token = NULL, lease_until = NULL,
                last_error = 'Circuit breaker refused invocation before ledger submission'
            WHERE id = :id AND status = 'IN_FLIGHT' AND claim_token = :token
              AND lease_until > clock_timestamp()
            """, nativeQuery = true)
    int deferUnattemptedClaim(@Param("id") UUID id, @Param("token") UUID token,
                              @Param("maxAttempts") int maxAttempts, @Param("delaySeconds") int delaySeconds);
}
