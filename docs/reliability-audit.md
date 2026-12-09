# SupplyPrint reliability audit and hardening

Review date: 9 December 2026. Baseline: `e22210b45506abfc92a1601a2033372eb0008093` (`main`).

## Assessment

SupplyPrint has a useful application foundation: tenant-scoped fingerprint queries,
PostgreSQL uniqueness, transactional enrollment/outbox writes, persistent inspection
attempts, and a default verification path that avoids synchronous ledger RPC.
The baseline nevertheless contains exploitable authentication paths, concurrent
session races, unclaimed outbox delivery and misleading failure states. It is a
prototype with some production-oriented components, not a qualified resilient
production system or an HFT-equivalent implementation.

This change keeps Java 17, Spring Boot, React, PostgreSQL/pgvector and the existing
model. It strengthens specific application guarantees and adds reproducible tests.
It makes no new model-accuracy, throughput, availability or latency claim.

## Findings and implemented responses

| Baseline finding | Failure consequence | Change |
|---|---|---|
| Wallet login checks a nonce but does not verify the signature | An authenticated ordinary user can request another wallet's identity | Remove wallet HTTP entry points; fail closed at service entry points |
| Published JWT signing defaults | An instance using the default accepts forged roles/tenant claims | Explicit private secret required; known old sample secrets rejected |
| Legacy product and benchmark routes are active under generic authentication | Shared legacy data and expensive demonstration operations bypass the core role/tenant policy | Core method/route allowlist, default denial, legacy controllers excluded from normal context |
| Refresh/login/logout read and overwrite session state without a shared lock | Duplicate rotations succeed; a stale refresh can undo logout | PostgreSQL row lock for all session mutations; whole-token refresh digests; explicit one-refresh-session-per-account behavior |
| Auth controllers catch infrastructure failures as credential/input failures or successful logout | Operators and clients cannot distinguish invalid credentials from unavailable persistence | Sanitized 401/409 for domain errors; 503 for DB/transaction availability; 500 for unexpected faults; failed revocation is not acknowledged |
| Enrollment checks existence before saving | Concurrent loser can become an incorrect database-outage response | Atomic `INSERT ... ON CONFLICT (tenant_id, product_id) DO NOTHING`; deterministic conflict and one fingerprint/outbox transaction |
| Success counters increment before commit | Rolled-back work appears successful in telemetry | Committed enrollment/result counters run after transaction commit |
| Vector conversion accepts non-finite, overflowed or zero vectors; NaN bypasses `< threshold` | Invalid evidence can produce a successful verification | Service-boundary dimension/float32/norm validation; robust model normalization; explicit `INVALID_EVIDENCE` audit decision |
| Required live-ledger failures return `MATCH` | A mandatory dependency check is silently waived | `LEDGER_UNAVAILABLE`, `verified=false`, no assertion of current confirmation; historical receipt remains labeled as historical |
| Pixel limit follows full image decoding | A compressed image can allocate its raster before rejection | Inspect dimensions with `ImageReader` before allocation; one production raster decode |
| Expensive image requests have no concurrency admission | Concurrent decoding/inference can consume memory and threads | Nonblocking image permit budget spanning parsing, inference and persistence; bounded rejection with 503/Retry-After |
| Rate limiter excludes authentication and keys by full URL | Repeated BCrypt work and path-varying requests escape intended budgets | Separate bounded auth and API budgets with stable peer keys; corrected Compose variable |
| Outbox reads all pending rows without claiming | Concurrent workers publish the same event; slow RPC holds a long DB transaction | Bounded single-row claims, committed ownership tokens/leases, external calls outside database transactions |
| Failed/null outbox responses can strand records as pending | Backlog appears retryable while no worker will select it | Explicit terminal/reconciliation states, persisted safe retry delay and attempt budget |
| Publish success followed by lost response/DB commit has no durable transaction identity | Blind retry can create duplicate external effects | Quarantine uncertain outcomes; no automatic resend; durable receipt evidence when available; explicit deployment gate |
| Old global chain identity differs from tenant/product DB identity; contract permits arbitrary overwrites | Application tenant isolation does not extend to the ledger | Keep ledger delivery gated off; document contract, identity, nonce, reconciliation and finality blockers |

Primary code locations are `security/SecurityConfig`, `service/AuthService`,
`controller/AuthController`, `service/FingerprintEnrollmentService`,
`service/FingerprintVerificationService`, `security/ImageCaptureValidator`,
`security/ImageAdmissionFilter`, `blockchain/BlockchainOutboxProcessor` and
`repository/BlockchainOutboxRepository` under
`backend/product-service/src/main/java/com/supplychain/productservice/`.

## The contracts this change establishes

### Enrollment and inspection

The database decides which concurrent enrollment wins for a tenant/product pair.
The winning fingerprint and its durable outbox intent share one transaction.
An outbox-write failure rolls back the fingerprint. A second tenant can use the
same product ID independently. This is conflict handling, not a caller-key
idempotency protocol: after a lost enrollment response, the caller must inspect
persisted evidence before deciding what happened.

Every returned successful inspection has its attempt persisted through the
service transaction. Distinct retakes remain distinct attempts. Repeating a
verification after a lost response can create another attempt; the change does
not silently deduplicate by image or product and erase legitimate retakes.
Unknown products, low similarity, invalid evidence, actual ledger mismatch and
unavailable required ledger evidence have different decision states. The UI
labels the new states explicitly.

The legacy feature hash format remains unchanged for compatibility. A future
canonical float32 serialization/model-version scheme must be versioned; silently
reinterpreting old hashes would invalidate existing evidence.

### Admission and failure budgets

| Control | Default in this change | Qualification boundary |
|---|---:|---|
| Concurrent image requests per process | 4 | Held until synchronous work actually finishes; no pretend cancellation of native inference |
| Compressed image bytes | 10 MiB | Multipart envelope separately bounded at 11 MiB |
| Decoded pixels | 16,000,000 | Header check precedes raster allocation |
| Servlet worker threads | 64 | Configurable; provisional resource budget, not measured capacity |
| Connection accept queue / connections | 64 / 512 | Upstream slow-client/request limits still need deployment qualification |
| DB connection acquisition | 2 seconds | Separate from SQL execution and transaction deadlines |
| JPA query timeout / service transaction timeout | 5 / 10 seconds | Driver/query cancellation and real outage behavior require fault tests |
| JDBC connection / socket timeout | 3 / 15 seconds | A socket timeout does not prove a mutation failed to commit |
| Ledger HTTP connect / total call | 3 / 5 seconds | No automatic transport retry for writes |
| Ledger receipt polling | 10 polls, 1-second intervals | Accepted transactions can outlive client timeouts |
| Graceful shutdown phase | 20 seconds | Process/DB restart under load remains an explicit experiment |

The limiter is local to one process and uses the servlet peer address. A reverse
proxy can aggregate clients under one address. A multi-instance or public
deployment needs a deliberate trusted-proxy and shared/adaptive admission policy.
No untrusted forwarded header is used to reset a budget.

### Ledger ownership and uncertainty

`PENDING -> IN_FLIGHT -> SENT` is only the successful path. A process crash,
lost reply, expired ownership or uncertain local completion goes to
`RECONCILIATION_REQUIRED`. Circuit denial before invocation is the narrowly
defined safe retry case. Neither exactly-once nor guaranteed at-least-once
external delivery is claimed. See [outbox recovery](outbox-recovery.md) for
lease fencing, receipt evidence, state transitions and migration instructions.

V10 is a coordinated migration. Stop and drain all old dispatchers first; do not
run old and new writers concurrently or roll an old writer back into the new
schema. Legacy pending/failed records become reconciliation work because their
external outcome cannot be proven from the old fields. Existing sent records
are preserved but not retrospectively certified.

## Verification record

| Evidence | Result recorded during implementation |
|---|---|
| Baseline isolated unit suite on Java 17 | 13 passed, 0 failed, 0 skipped |
| Candidate unit/MVC suite | 75 passed, 0 failed, 0 skipped after independent review fixes |
| Frontend tests | 17 passed across 3 suites |
| Frontend production build | Passed |
| Real PostgreSQL integration suite | Pending CI execution; missing local Docker is not a passing result |
| k6 harness syntax and offline response-contract checks | Passed; no live load test |
| Real-image performance, kill/restart, DB outage, restoration | NOT RUN; see qualification register |

The new CI workflow runs `mvn clean verify` with real PostgreSQL/pgvector
Testcontainers, frontend tests and a production frontend build. It preserves
Surefire reports. It does not deploy the application, run a paid service, submit
ledger transactions, or convert test success into a production-readiness label.

## Remaining release gates

1. **Caller-key retry semantics:** tenant/operation-scoped keys, request-content
   binding, atomic stored results, retention policy, and process-death tests at
   commit/response boundaries. Preserve explicit retake identity.
2. **Ledger protocol:** authorized/immutable contract behavior, versioned tenant
   keys, durable signer nonce allocation, transaction reconciliation, finality
   and reorganization policy. The default dispatch gate stays false.
3. **Operational recovery:** actual process kills, DB unavailability and restart,
   disk pressure, backup restoration into a fresh instance, and measured recovery
   and data-loss intervals. A single host and its local backup share a failure
   domain.
4. **Workload qualification:** approved captures, real endpoint mix, corpus and
   tenant distribution, open arrival-rate load, all failures/drops, repeated
   p50/p95/p99/p99.9 measurements, and overload/recovery experiments on named
   hardware. Historical dashboard timings do not establish image-path capacity.
5. **Audit reproducibility:** record model/configuration/threshold and fingerprint
   revisions, version canonical evidence hashing, and define retention and
   tamper-evidence requirements.
6. **Deployment security and maintenance:** dependency/container vulnerability
   review, supported runtime upgrade qualification, production secrets, trusted
   ingress, tenant membership/invitations and least-privilege DB roles. Existing
   access JWTs retain their configured lifetime; logout revokes refresh state,
   not every already-issued bearer token immediately.
7. **Product validity:** controlled held-out physical captures and defensible
   accuracy evaluation. Infrastructure tests using generated fixtures establish
   mechanics only.

## Engineering method

For each future change: state the invariant, construct a failure/concurrency
experiment, make the smallest implementation that preserves the invariant,
measure the relevant cost, then keep the evidence tied to the exact revision.
Useful review questions include: what if the acknowledgment disappears, the
worker wakes after its lease, the process dies between two writes, or the
dependency stays slow while more work arrives?

The reasoning follows primary material on [idempotent APIs](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/),
[timeouts and retries](https://aws.amazon.com/builders-library/timeouts-retries-and-backoff-with-jitter/),
[PostgreSQL queue locking](https://www.postgresql.org/docs/15/sql-select.html),
[resource-aware overload handling](https://sre.google/sre-book/handling-overload/),
and [open versus closed load models](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/open-vs-closed/).
These sources support the engineering principles; the actual application claims
must be supported by this repository's tests and experiments.
