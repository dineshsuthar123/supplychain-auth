# SupplyPrint reliability qualification

Status: **qualification experiments below NOT RUN for this change**. This file
defines the evidence required to claim a property. It does not convert historical
benchmark numbers or unit-test results into a production guarantee. The code
review and implemented fixes are tracked separately in
[reliability-audit.md](reliability-audit.md).

The target is predictable behavior under concurrency, overload and failures.
There is no claim of equivalence to a particular trading firm's architecture or
latency. Qualification uses the existing Spring Boot/PostgreSQL stack and local
tools; no paid infrastructure is required for these experiments.

## Contracts to establish first

1. **Tenant boundary:** every command, evidence lookup and retry resolves the
   authenticated tenant. Identical product IDs or request keys in different
   tenants must not expose or overwrite another tenant's data.
2. **Durable acknowledgment:** an accepted enrollment must have its fingerprint
   and outbox intent committed together. A successful verification must have its
   audit attempt committed. An HTTP timeout is an unknown outcome until checked;
   it does not prove that a transaction rolled back.
3. **Retry semantics:** define whether a retry is the same logical command or a
   new inspection. Enrollment conflicts are not a full idempotency protocol.
   Repeating a verification currently represents another inspection attempt;
   do not require one audit row across retries until an explicit command-key
   contract is implemented. A future idempotency key must be tenant/operation
   scoped, bind request content, and commit with the protected mutation.
4. **Ledger semantics:** database acceptance and ledger confirmation are different
   states. Outbox leasing cannot eliminate the publish-success/acknowledgment-loss
   window. Exactly-once effects need sink deduplication or reconciliation. A failed
   required live-ledger check must have an explicit unavailable outcome.
5. **Bounded work:** enumerate limits for body size, decoded image dimensions,
   admitted inference work, servlet/executor queues, DB connections, queries,
   locks, outbound calls and retries. Each limit needs an observable rejection or
   expiry behavior. A timeout wrapper alone does not prove underlying work stops.

These are proposed qualification contracts. Use actual API behavior and the audit
to distinguish implemented, tested and pending properties.

## Experiment register

Run against an isolated local database with approved inputs. Capture the exact
commit and run manifest before changing a limit or injecting a fault. An expected
HTTP failure during a fault is evidence to classify; it is not a failed business
invariant. Every experiment must check persisted state after recovery.

| ID | Experiment | Acceptance evidence | Status |
|---|---|---|---|
| Q01 | Real-image baseline with pre-enrolled products and valid role | HTTP and recorded-decision contract; exact product/tenant; real ONNX profile; audit rows for successful attempts; no fallback vectors | NOT RUN |
| Q02 | Conflicting enrollments; same and different tenants | One fingerprint/outbox pair for each accepted identity; defined conflicts; no partial writes or tenant crossover | NOT RUN |
| Q03 | Enrollment killed before commit, after commit, and before response delivery | Pre-commit writes roll back; committed rows survive process restart; ambiguous response resolved from persisted state without invented success | NOT RUN |
| Q04 | Graceful API restart under verification load | Outstanding work drains or fails within the declared budget; successful responses retain their audit rows; process resumes serving | NOT RUN |
| Q05 | Abrupt API process kill under load | All observed successful responses have persisted evidence after restart; failures/unknown outcomes remain accounted for; no resource leakage across recovery | NOT RUN |
| Q06 | PostgreSQL unavailable, then restored | Requests fail within documented deadlines; finite queues/connections/memory; no fabricated success; service recovers without manual data repair | NOT RUN |
| Q07 | Sustained offered load above measured capacity, then normal load | Controlled rejection; successful work remains correct; queue/memory bounds hold; latency/backlog return to the predeclared recovery band | NOT RUN |
| Q08 | Multiple outbox workers, expired claims, stale completion | Claim ownership respected; crashed claims recover; stale worker cannot overwrite a newer claim; stable event identity preserved | NOT RUN |
| Q09 | Sink accepts delivery; dispatcher dies before recording success | Duplicate delivery is reconciled or deduplicated by the sink; otherwise record the unresolved duplicate-effect limitation | NOT RUN |
| Q10 | Poison outbox event and manual retry | Bounded retry policy, visible retained failure, auditable retry, no silent event loss; aggregate ordering requirement verified if applicable | NOT RUN |
| Q11 | Backup restored into a fresh local database instance | Schema/extensions, tenants, fingerprints, attempts and outbox state verified; actual data-loss interval and recovery time recorded | NOT RUN |

Q08–Q10 need a controlled ledger test sink or local chain that can reproduce
ambiguous outcomes. The default Compose configuration disables blockchain writes;
running that configuration cannot qualify ledger delivery. Process restart on the
same intact database does not qualify database loss or physical host loss.

Use deterministic fault hooks for Q03 and Q09 when necessary. A randomly timed
`kill` cannot prove that a particular commit/broadcast boundary was exercised.

## Real-image open-model harness

[performance/k6_reliability.js](../performance/k6_reliability.js) sends one
multipart `POST /api/verify/image` per scheduled iteration. It uses k6's
`constant-arrival-rate` executor, with no automatic retry or think-time delay.
The target is restricted to loopback addresses for local qualification.

Requirements:

- A running local stack using actual ONNX inference; verify the active profile,
  model hash and configuration. Do not use the development fallback embedding.
- An existing access token for a verifier/manufacturer/admin in the correct
  tenant, valid for the whole run. The runner neither registers an account nor
  refreshes tokens. Authentication expiry is reported as failure.
- Approved JPEG/PNG captures, with enrollment already performed through the
  application API. Follow [dataset instructions](../performance/datasets/README.md)
  and [real-image benchmarking](benchmarking.md). The default dataset is empty.
- A local k6 installation. Record its exact version; this harness has not been
  qualified by a live service run in this change.

The runner checks enrollment evidence and performs one preflight verification
per capture. These requests write inspection attempts and are tagged
`phase=preflight`; they are excluded from custom `verify_*` metrics. Every measured
response must have HTTP 200, the requested product ID, a decision consistent with
`verified`, finite cosine confidence, a boolean ledger-confirmation field, a UUID
attempt ID, and a creation time. `UNKNOWN_PRODUCT` fails this pre-enrolled workload.

`MATCH`, `NO_MATCH` and `LEDGER_MISMATCH` can all be valid recorded **pipeline
outcomes**. These checks do not establish detection accuracy, prove the audit row
exists, or prove the ledger assertion is truthful. Perform the independent DB and
ledger checks in the experiment register. An optional expected decision is a
fixture regression expectation, not a field-accuracy label.

### Minimal run from the repository root (PowerShell)

Populate an existing token through your local environment/session. Do not commit
tokens or captures. This example offers one request per second for one minute;
these are conservative starting inputs, not an achieved capacity claim.

```powershell
New-Item -ItemType Directory -Force performance/results | Out-Null
$env:BENCHMARK_TOKEN = '<existing-local-access-token>'
$env:BENCHMARK_PRODUCT_ID = 'PRODUCT-001'
$env:BENCHMARK_IMAGE = (Resolve-Path 'performance/datasets/sample/verify/genuine/PRODUCT-001__view-01.jpg').Path
$env:BENCHMARK_COMMIT = (git rev-parse HEAD)
$env:BENCHMARK_MACHINE = '<CPU; physical/logical cores; RAM; OS; container limits; generator placement>'
$env:BENCHMARK_RATE = '1'
$env:BENCHMARK_DURATION = '1m'
k6 version
k6 run --out json=performance/results/reliability-points.json performance/k6_reliability.js
```

The runner writes `performance/results/reliability-summary.json`. Set
`BENCHMARK_REPORT` to a unique existing-directory path for each run. Preserve the
exit code, console output, raw points and summary. The summary retains k6's native
schema rather than assuming the pre-v2 or v2 summary layout. It never manufactures
an overall qualification PASS from HTTP statistics.

For multiple pre-enrolled products, set `BENCHMARK_INPUTS` to an absolute path to
a local JSON array (maximum 32 entries). Every `image` path should also be absolute:

```json
[
  { "productId": "PRODUCT-001", "image": "C:/approved/captures/product-001-view.jpg" },
  { "productId": "PRODUCT-002", "image": "C:/approved/captures/product-002-view.png" }
]
```

Inputs are selected round robin. Repeated images against one or a few identities
are a cache-friendly micro-workload; label the result accordingly. Record the
larger persisted corpus size and product/input skew before generalizing.

### Configuration and interpretation

| Environment variable | Default / meaning |
|---|---|
| `SUPPLYPRINT_BASE_URL` | `http://localhost:10000`; loopback HTTP(S) origin only |
| `BENCHMARK_TOKEN` | Required existing access token; excluded from reports |
| `BENCHMARK_IMAGE`, `BENCHMARK_PRODUCT_ID` | One approved local image and existing product |
| `BENCHMARK_INPUTS` | Optional JSON input list; overrides the single-image pair |
| `BENCHMARK_RATE`, `BENCHMARK_DURATION` | `1` iteration/second, `1m`; positive integer rates and duration such as `30s` or `5m` |
| `BENCHMARK_VUS`, `BENCHMARK_MAX_VUS` | `4`, same as initial VUs; finite generator concurrency |
| `BENCHMARK_REQUEST_TIMEOUT` | `10s`; client request budget, not a server cancellation guarantee |
| `BENCHMARK_P95_MS`, `BENCHMARK_P99_MS` | Optional positive budgets for valid-response HTTP duration; unset means no latency threshold |
| `BENCHMARK_DATASET_LABEL` | `sample/prototype dataset only`; document provenance separately |
| `BENCHMARK_SCENARIO_LABEL` | `steady-state`; label each baseline, fault, overload and recovery run |
| `BENCHMARK_COMMIT`, `BENCHMARK_MACHINE` | Evidence metadata; `UNRECORDED` is not acceptable for a published result |
| `BENCHMARK_REPORT` | `performance/results/reliability-summary.json`; parent directory must exist |

The default gates require some started work, zero verification failures and zero
generator-dropped iterations. Fault/overload runs may intentionally fail those
gates; preserve that outcome and assess their separate recovery contract. Do not
relax thresholds afterward to relabel a failed capacity run as successful.

Read the counters together:

- `nominalOfferedIterationsForFullRun` is the configured arrival budget, not an
  observed count. An aborted run may never offer that full budget.
- `verify_started` and `verify_completed` distinguish admitted generator work
  from completed HTTP calls. Inspect any gap and k6 interrupted iterations.
- `verify_contract_successes`, `verify_failures`, `verify_http_failures` and
  `verify_semantic_failures` distinguish valid responses from HTTP/body failures.
- `verify_overload_responses` counts HTTP 429/503; both remain failures in the
  steady-state contract. Preserve HTTP status/error metrics for diagnosis.
- `dropped_iterations` records work the generator could not start. Insufficient
  VUs or generator saturation invalidate a claim that the configured offered
  rate reached the service. Do not silently omit this count.
- `verify_http_duration_ms` includes all measured HTTP responses;
  `verify_success_duration_ms` includes only valid responses. Both use k6's
  sending + waiting + receiving duration, excluding connection setup and generator
  scheduling delay. Raw built-in HTTP timing metrics retain the other components.

The harness hashes each supplied capture and records size/product mapping; raw
image bytes and the token are not written to the report. k6's `open()` retains
input bytes per VU, so inspect generator memory as well as service memory. Do not
interpret a load-generator bottleneck as a service capacity limit.

## Evidence manifest for every experiment

Keep this beside the raw results under the ignored `performance/results/` folder.
Replace every placeholder; do not put secrets in it. The harness auto-records
only a subset of these fields.

```yaml
experiment: Q01
status: NOT_RUN
started_at_utc: null
finished_at_utc: null
commit: UNRECORDED
working_tree_diff_sha256: UNRECORDED
host: {cpu: UNRECORDED, cores: UNRECORDED, ram: UNRECORDED, os: UNRECORDED}
placement: {generator: UNRECORDED, api: UNRECORDED, database: UNRECORDED}
limits: {api_cpu: UNRECORDED, api_memory: UNRECORDED, database_memory: UNRECORDED}
runtime: {jdk: UNRECORDED, jvm_flags: UNRECORDED, k6: UNRECORDED}
database: {version: UNRECORDED, pgvector: UNRECORDED, migrations: UNRECORDED}
data: {tenants: UNRECORDED, fingerprints: UNRECORDED, attempts: UNRECORDED, outbox: UNRECORDED}
workload: {capture_manifest: UNRECORDED, provenance: UNRECORDED, skew: UNRECORDED}
configuration: {active_profiles: UNRECORDED, model_sha256: UNRECORDED, rate_limit: UNRECORDED}
durability: {fsync: UNRECORDED, synchronous_commit: UNRECORDED, storage: UNRECORDED}
ledger: {enabled: UNRECORDED, sink: UNRECORDED, required_live_check: UNRECORDED}
budgets: {latency: UNDECLARED, recovery_time: UNDECLARED, acceptable_data_loss: UNDECLARED}
fault: {type: none, injected_at_utc: null, recovered_at_utc: null, evidence: null}
artifacts: {summary: null, raw_points: null, service_metrics: null, state_checks: null}
outcome: {passed_invariants: [], failed_invariants: [], unknown_outcomes: [], limitations: []}
```

Collect request latency, successful business-operation counts, errors/rejections,
CPU/RSS, JVM heap/GC, inference concurrency, DB-pool occupancy/wait, lock waits,
queue depth and oldest pending outbox age as available. Mark missing measurements
as missing. Compare repeat runs on equivalent hardware/data/configuration, with
cold and warmed state labeled. Historical Locust results remain historical;
closed-model and open-model tests answer different workload questions.

## Failure and recovery procedure

1. Establish a small valid baseline and record relevant DB invariants/counts in a
   dedicated tenant. Record configured timeouts and the expected recovery budget.
2. Start the measured run. In another local terminal, record the fault timestamp
   and apply exactly one fault. For Q04 use `docker compose restart product-service`.
   For Q05 use `docker compose kill -s SIGKILL product-service`, followed by
   `docker compose up -d product-service`. For Q06 stop and later start only the
   local `postgresql` service. Do not remove its volume.
3. Preserve errors and interrupted operations, recover the dependency, and run a
   fresh baseline. A green health response alone does not establish recovery;
   validate a recorded verification and inspect queue/resource behavior.
4. Reconcile successful responses with persisted attempts and enrollment/outbox
   pairs. A timed-out verification can have committed an attempt; classify that
   ambiguity instead of deleting the row or calling it corruption. Check isolation.
5. Report measured time to restored useful service, data loss/unknown outcomes,
   backlog drain and remaining limitations. A single run establishes only the
   observed fault case; it is not an availability percentage.

For Q07, choose the starting rate from the measured local baseline, then increase
it until a declared resource/latency budget or rejection point is reached. Return
to the initial rate and measure recovery. Use separately labeled runs or a
deliberately recorded external load profile; this harness itself uses one constant
rate. Record any local rate-limit override and restore it afterward. Do not
disable authentication, tenant checks or response validation to raise throughput.

### Backup restore drill (Q11)

Create a backup using a documented PostgreSQL procedure and record the backup
time, source transaction boundary and checksum. Restore into a **new local
instance/database**, leaving the source intact. Verify required pgvector
extension/version, Flyway history, row counts, tenant ownership, product hashes,
audit evidence and pending outbox identities. Start an application against the
restored copy with ledger delivery disabled, then run real-image/evidence checks.
Re-enabling delivery requires reconciliation of any events whose sink outcome
was already committed before the backup boundary.

Record the newest source operation recoverable from the backup and elapsed time
until useful service resumes. A logical `pg_dump`/restore qualifies only that
backup's data-loss interval; it does not prove continuous point-in-time recovery.
PITR requires a suitable base backup plus complete archived WAL and its own drill.
A second database on the same laptop exercises the procedure, not host-loss
resilience; an only backup on that laptop shares its failure domain.

## Primary references

- [AWS: Making retries safe with idempotent APIs](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/)
  — request identity, atomic recording, payload mismatch and retention.
- [AWS: Timeouts, retries, and backoff with jitter](https://aws.amazon.com/builders-library/timeouts-retries-and-backoff-with-jitter/)
  — ambiguous side effects, finite resources and retry amplification.
- [PostgreSQL 15: SELECT locking clauses](https://www.postgresql.org/docs/15/sql-select.html)
  — `SKIP LOCKED` for queue consumers and its limitations.
- [PostgreSQL 15: Transaction isolation](https://www.postgresql.org/docs/15/transaction-iso.html)
  — concurrent updates and whole-transaction retries.
- [Debezium: Outbox Event Router](https://github.com/debezium/debezium/blob/main/documentation/modules/ROOT/pages/transformations/outbox-event-router.adoc)
  — stable event IDs for deduplication and aggregate keys for ordering; no
  requirement to introduce Debezium into this project.
- [Google SRE: Handling Overload](https://sre.google/sre-book/handling-overload/)
  — resource-based capacity and controlled overload behavior.
- [Grafana k6: Open and closed models](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/open-vs-closed/)
  and [arrival-rate VU allocation](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/arrival-rate-vu-allocation/)
  — coordinated omission, offered load and dropped iterations.
- [PostgreSQL 15: Continuous Archiving and PITR](https://www.postgresql.org/docs/15/continuous-archiving.html)
  — recovery boundaries, WAL requirements and archive lag.
