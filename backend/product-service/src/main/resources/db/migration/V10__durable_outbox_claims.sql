-- Earlier workers could submit to the ledger and crash before recording any attempt.
-- There is no durable transaction identity with which to prove old rows were unsent.
-- Conservatively quarantine legacy work rather than replay an uncertain external effect.
ALTER TABLE blockchain_outbox ALTER COLUMN status TYPE VARCHAR(32);
ALTER TABLE blockchain_outbox
    ADD COLUMN next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN claim_token UUID,
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD COLUMN observed_transaction_hash VARCHAR(66),
    ADD COLUMN observed_block_number BIGINT;

UPDATE blockchain_outbox
SET status = 'RECONCILIATION_REQUIRED', processed_at = CURRENT_TIMESTAMP,
    last_error = 'Legacy worker outcome not provably unsent; reconcile before any manual replay'
WHERE status IN ('PENDING', 'FAILED');

ALTER TABLE blockchain_outbox
    ADD CONSTRAINT ck_outbox_status CHECK
        (status IN ('PENDING', 'IN_FLIGHT', 'SENT', 'FAILED', 'RECONCILIATION_REQUIRED')),
    ADD CONSTRAINT ck_outbox_claim CHECK
        ((status = 'IN_FLIGHT' AND claim_token IS NOT NULL AND lease_until IS NOT NULL)
         OR (status = 'RECONCILIATION_REQUIRED' AND lease_until IS NULL)
         OR (status NOT IN ('IN_FLIGHT', 'RECONCILIATION_REQUIRED') AND claim_token IS NULL AND lease_until IS NULL)),
    ADD CONSTRAINT ck_outbox_observed_receipt CHECK
        ((observed_transaction_hash IS NULL AND observed_block_number IS NULL)
         OR (observed_transaction_hash IS NOT NULL AND observed_block_number IS NOT NULL
             AND observed_transaction_hash ~ '^0x[0-9a-fA-F]{64}$' AND observed_block_number >= 0)),
    ADD CONSTRAINT ck_outbox_attempts CHECK (attempts >= 0);

CREATE INDEX idx_outbox_due_claim ON blockchain_outbox(next_attempt_at, created_at, id)
    WHERE status = 'PENDING';
CREATE INDEX idx_outbox_expired_claim ON blockchain_outbox(lease_until)
    WHERE status = 'IN_FLIGHT';
