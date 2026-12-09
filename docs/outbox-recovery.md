# Ledger outbox: ownership, uncertainty, and recovery

## Deployment status

Ledger delivery remains disabled by default. `supplyprint.outbox.delivery-authorized=false` is an additional dispatch gate even if blockchain credentials are present. Enabling this gate is a deployment decision after all of these blockers are resolved:

1. Deploy and review a contract whose registration/update authorization is enforced. The repository's existing `ProductRegistrar.sol` permits arbitrary callers to overwrite a product hash.
2. Introduce a versioned tenant-qualified ledger identity. Existing database identity is `(tenant_id, product_id)` while the existing contract uses global `productId`. Existing attestations need an explicit migration/reconciliation policy.
3. Implement durable signer nonce allocation and transaction reconciliation before concurrent workers share a wallet. Row ownership prevents duplicate processing of one event; it does not coordinate Ethereum nonces across different events.
4. Configure and verify the intended chain ID, contract address and provider. `blockchain.chain-id` must be positive before the client reports itself ready.
5. Agree on receipt finality and reorganization policy. A successful receipt is evidence of inclusion, not proof against a later chain reorganization.

This patch does not deploy or fix the smart contract, rewrite past attestations, send transactions, or invent evidence of delivery.

## Guarantees and deliberate limits

Enrollment still commits its fingerprint and publication intent together. The dispatcher takes a PostgreSQL row lock using `FOR UPDATE SKIP LOCKED`, persists a unique ownership token and lease, and commits that short transaction before any RPC call. Each cycle claims at most the configured batch size, one row at a time. Lease calculations and ownership checks use the database clock. New due-time and lease columns are `TIMESTAMPTZ` mapped to Java `Instant`, so different database-session time zones cannot shift their deadlines. Historical creation/processing timestamp columns are unchanged.

A successful receipt must contain success status, a 32-byte transaction hash, and a nonnegative block number representable by the database's signed 64-bit field. The owner may mark `SENT` only while its token and lease remain valid. `SENT` and the matching tenant/product/feature-hash fingerprint confirmation commit in the same transaction. Failure of either update rolls both back. A stale owner cannot attach a receipt to a newer claim or a different fingerprint.

Valid receipt evidence is first committed in its own short, token-fenced transaction as `observed_transaction_hash` and `observed_block_number`. Quarantine retains the claim token but clears the lease, allowing a late receipt for that same attempt to be recorded without approving completion or resubmission. A different/new owner or a completed row rejects the old token. Observed evidence is distinct from accepted fingerprint confirmation. If the database is unavailable when evidence arrives, durable recording still depends on database recovery; logs retain the receipt hash, and the claim cannot be automatically replayed.

A conventional at-least-once outbox resends uncertain effects and therefore requires receiver idempotency. This dispatcher deliberately stops automatic delivery when an external effect is uncertain. It provides durable intent and guarded local transitions; it does **not** promise at-least-once or exactly-once end-to-end delivery. A record may be quarantined even if the worker died before it actually sent anything. This conservative loss of delivery availability is preferable to silently creating another effect without durable transaction identity.

## States

| State | Meaning | Automatic next action |
|---|---|---|
| `PENDING` | Eligible when its persisted delay has elapsed and its claim budget remains | One worker claims it |
| `IN_FLIGHT` | A committed owner token and lease exist; submission may occur or have occurred | Owner records evidence, or expiry quarantines it |
| `SENT` | A validated receipt and matching fingerprint confirmation committed together | None |
| `FAILED` | Circuit denial exhausted the claim budget without invoking submission | Operator investigation |
| `RECONCILIATION_REQUIRED` | External effect is unknown, ownership expired, legacy history is ambiguous, or completion could not be recorded safely | Operator investigation; no automatic resend |

The only automatic retry is a Resilience4j `CallNotPermittedException` produced before the write method is invoked. Its delay is persisted; the fifth default claim becomes explicitly `FAILED`. Ordinary network errors, timeouts, missing/failed/malformed receipts and unexpected write exceptions are uncertain outcomes. Write-side `@Retry` and the old null-returning write fallback have been removed.

The worker never automatically reclaims an expired `IN_FLIGHT` record. Expiry moves it to `RECONCILIATION_REQUIRED`. Late completion is fenced out. Recovery and exhausted-row housekeeping are also bounded and skip locked rows.

## Migration impact

`V10__durable_outbox_claims.sql` adds claim/lease/due-time fields and database state constraints. It conservatively changes every legacy `PENDING` or `FAILED` row to `RECONCILIATION_REQUIRED`. Even an old row with `attempts=0` might have been submitted successfully before the process crashed and rolled back its local transaction. Existing `SENT` rows and fingerprint confirmations are preserved; their external validity is not newly certified.

**Stop and drain every old dispatcher before applying V10.** Prevent old processes from restarting or continuing in-flight submission during migration. Old workers do not understand the new ownership protocol or delivery gate, so mixed-version operation is unsafe. If an old in-flight write cannot be drained with a known outcome, retain it for reconciliation. Rolling back to old workers after migration is also unsafe; rollback requires a deliberate compatible schema/protocol and backlog plan, not just replacing the application image.

Take a database backup and inspect the legacy backlog before applying the migration in a deployed environment. Fresh enrollments after migration still create `PENDING` rows. They remain queued while the delivery gate is false.

## Configuration

| Property | Default | Purpose |
|---|---:|---|
| `supplyprint.outbox.delivery-authorized` | `false` | Explicit gate pending deployment blockers |
| `supplyprint.outbox.batch-size` | `10` | Maximum claims per scheduler cycle; bounded housekeeping |
| `supplyprint.outbox.lease-seconds` | `120` | Ownership deadline; expiry causes reconciliation |
| `supplyprint.outbox.retry-delay-seconds` | `60` | Persisted delay for calls refused before invocation |
| `supplyprint.outbox.max-attempts` | `5` | Claim budget for safe pre-invocation retries |
| `supplyprint.outbox.interval-ms` | `10000` | Delay between scheduler cycles |
| `blockchain.chain-id` | `0` | Must be explicitly configured to a positive target chain ID |

Receipt polling is bounded to 10 polls with a one-second interval. HTTP connection/read/write/call bounds are configured separately in `Web3jConfig`. These are operation bounds, not a promise that an accepted transaction is cancelled on timeout. Timeout, lease expiry or process shutdown never proves an external write failed.

## Investigation procedure

1. Inspect event ID, tenant, product ID, feature hash, status, attempts, timestamps, observed receipt hash/block and `last_error`. Monitor `blockchain.outbox.reconciliation.count` as well as pending count and stale-completion count.
2. Establish the exact chain, contract, signer, nonce/transaction evidence and original submission window. A temporarily missing receipt is insufficient proof that submission never happened.
3. If accepted, validate the transaction payload, tenant-qualified identity, receipt and required finality before repairing the database. Completion must update the outbox and matching fingerprint atomically and leave an operator audit record.
4. If the result cannot be established, keep the record in reconciliation. Do not reset attempts or change it to `PENDING` just to clear an alert.
5. A manually approved replay requires proof of no effect or an idempotent receiver protocol. That workflow is intentionally not exposed as an unaudited automatic endpoint in this patch.

## Verification

`BlockchainOutboxProcessorTest` covers the dispatch gate, transactions around RPC, missing and malformed receipts, ambiguous send, stale completion, completion rollback, circuit refusal and batch limits.

`BlockchainOutboxIntegrationTest` uses real PostgreSQL/pgvector via Testcontainers. It exercises two workers, skipped row locks, committed claims visible during RPC, lease expiry, retained late receipts, stale-owner fencing, time-zone-independent deadlines, atomic rollback, lost external replies, mismatched fingerprints, persisted delay and retry exhaustion, and legacy migration. Docker is required; a missing Docker runtime is a blocked integration run, not a passing qualification. No test submits to a real blockchain.
