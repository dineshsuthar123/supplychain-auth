// Real-image pipeline qualification. See docs/reliability-qualification.md.
// Run locally with an existing account and pre-enrolled products. No enrollment,
// token creation, synthetic embeddings, remote imports, or automatic retries.
import http from 'k6/http';
import { check } from 'k6';
import execution from 'k6/execution';
import crypto from 'k6/crypto';
import { Counter, Rate, Trend } from 'k6/metrics';

function positiveInteger(name, fallback) {
  const value = Number(__ENV[name] || fallback);
  if (!Number.isSafeInteger(value) || value <= 0) throw new Error(`${name} must be a positive integer`);
  return value;
}

function durationMs(value, name) {
  const match = /^(\d+)(ms|s|m|h)$/.exec(value);
  const units = { ms: 1, s: 1000, m: 60000, h: 3600000 };
  if (!match || Number(match[1]) <= 0) throw new Error(`${name} requires a positive duration such as 30s or 5m`);
  return Number(match[1]) * units[match[2]];
}

const BASE_URL = (__ENV.SUPPLYPRINT_BASE_URL || 'http://localhost:10000').replace(/\/$/, '');
if (!/^https?:\/\/(localhost|127\.0\.0\.1|\[::1\])(:\d{1,5})?$/.test(BASE_URL)) {
  throw new Error('This qualification harness targets a loopback URL, e.g. http://localhost:10000');
}
const TOKEN = __ENV.BENCHMARK_TOKEN;
if (!TOKEN || /\s/.test(TOKEN)) throw new Error('BENCHMARK_TOKEN must contain an existing access token');
const RATE = positiveInteger('BENCHMARK_RATE', 1);
const DURATION = __ENV.BENCHMARK_DURATION || '1m';
const DURATION_MS = durationMs(DURATION, 'BENCHMARK_DURATION');
const REQUEST_TIMEOUT = __ENV.BENCHMARK_REQUEST_TIMEOUT || '10s';
const REQUEST_TIMEOUT_MS = durationMs(REQUEST_TIMEOUT, 'BENCHMARK_REQUEST_TIMEOUT');
const VUS = positiveInteger('BENCHMARK_VUS', 4);
const MAX_VUS = positiveInteger('BENCHMARK_MAX_VUS', VUS);
if (MAX_VUS < VUS) throw new Error('BENCHMARK_MAX_VUS must be at least BENCHMARK_VUS');

const definitions = __ENV.BENCHMARK_INPUTS
  ? JSON.parse(open(__ENV.BENCHMARK_INPUTS))
  : [{ productId: __ENV.BENCHMARK_PRODUCT_ID, image: __ENV.BENCHMARK_IMAGE }];
if (!Array.isArray(definitions) || definitions.length < 1 || definitions.length > 32) {
  throw new Error('Provide 1 to 32 approved captures through BENCHMARK_INPUTS or BENCHMARK_IMAGE');
}
const DECISIONS = ['MATCH', 'NO_MATCH', 'LEDGER_MISMATCH'];
const inputs = definitions.map((entry, index) => {
  if (!entry || typeof entry.productId !== 'string' || !entry.productId.trim()
      || Array.from(entry.productId).length > 255 || typeof entry.image !== 'string' || !entry.image) {
    throw new Error(`Input ${index} requires a productId and local image path`);
  }
  if (entry.expectedDecision !== undefined && !DECISIONS.includes(entry.expectedDecision)) {
    throw new Error(`Input ${index} has an unsupported expectedDecision`);
  }
  const bytes = open(entry.image, 'b');
  if (!bytes.byteLength || bytes.byteLength > 10 * 1024 * 1024) {
    throw new Error(`Input ${index} must be nonempty and at most 10 MiB`);
  }
  const magic = new Uint8Array(bytes);
  const png = magic.length >= 8 && [137, 80, 78, 71, 13, 10, 26, 10].every((value, i) => magic[i] === value);
  const jpeg = magic.length >= 3 && magic[0] === 255 && magic[1] === 216 && magic[2] === 255;
  if (!png && !jpeg) throw new Error(`Input ${index} must have a JPEG or PNG signature`);
  return {
    productId: entry.productId,
    expectedDecision: entry.expectedDecision,
    bytes,
    size: bytes.byteLength,
    sha256: crypto.sha256(bytes, 'hex'),
    filename: `capture-${index}.${png ? 'png' : 'jpg'}`,
    contentType: png ? 'image/png' : 'image/jpeg',
  };
});
if (inputs.reduce((total, input) => total + input.size, 0) > 64 * 1024 * 1024) {
  throw new Error('Use a capture set of at most 64 MiB; account for per-VU input memory when sizing the generator');
}

const started = new Counter('verify_started');
const completed = new Counter('verify_completed');
const succeeded = new Counter('verify_contract_successes');
const failed = new Counter('verify_failures');
const httpFailed = new Counter('verify_http_failures');
const semanticFailed = new Counter('verify_semantic_failures');
const rejected = new Counter('verify_overload_responses');
const failureRate = new Rate('verify_failure_rate');
const outcomes = new Counter('verify_decisions');
const duration = new Trend('verify_http_duration_ms', true);
const successfulDuration = new Trend('verify_success_duration_ms', true);

const thresholds = {
  verify_started: ['count>0'],
  verify_failure_rate: ['rate==0'],
  dropped_iterations: ['count==0'],
};
for (const [name, percentile] of [['BENCHMARK_P95_MS', 95], ['BENCHMARK_P99_MS', 99]]) {
  if (__ENV[name]) {
    thresholds.verify_success_duration_ms = thresholds.verify_success_duration_ms || [];
    thresholds.verify_success_duration_ms.push(`p(${percentile})<${positiveInteger(name, 1)}`);
  }
}

export const options = {
  scenarios: {
    real_image_verification: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: VUS,
      maxVUs: MAX_VUS,
      gracefulStop: `${Math.ceil(REQUEST_TIMEOUT_MS / 1000) + 5}s`,
    },
  },
  setupTimeout: `${Math.ceil((inputs.length * 2 * REQUEST_TIMEOUT_MS + 10000) / 1000)}s`,
  thresholds,
  summaryTrendStats: ['count', 'min', 'med', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
  // Never put access tokens, product IDs, or capture paths in metric tags.
  systemTags: ['status', 'method', 'name', 'scenario', 'expected_response', 'error_code'],
};

function params(name, phase) {
  return {
    headers: { Authorization: `Bearer ${TOKEN}` },
    timeout: REQUEST_TIMEOUT,
    redirects: 0,
    tags: { name, phase },
  };
}

function verify(input, phase) {
  return http.post(`${BASE_URL}/api/verify/image`, {
    productId: input.productId,
    image: http.file(input.bytes, input.filename, input.contentType),
  }, params('POST /api/verify/image', phase));
}

function responseContract(response, input) {
  let body;
  try { body = response.json(); } catch (_) { return { valid: false, decision: 'INVALID_RESPONSE' }; }
  const decision = body && DECISIONS.includes(body.decision) ? body.decision : 'INVALID_RESPONSE';
  const valid = response.status === 200 && body !== null && typeof body === 'object'
    && decision !== 'INVALID_RESPONSE' && body.productId === input.productId
    && typeof body.verified === 'boolean' && body.verified === (decision === 'MATCH')
    && typeof body.blockchainConfirmed === 'boolean'
    && (!body.blockchainConfirmed || decision === 'MATCH')
    && typeof body.confidence === 'number' && Number.isFinite(body.confidence)
    && body.confidence >= -1.000001 && body.confidence <= 1.000001
    && typeof body.attemptId === 'string'
    && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(body.attemptId)
    && typeof body.createdAt === 'string' && Number.isFinite(Date.parse(body.createdAt))
    && (input.expectedDecision === undefined || input.expectedDecision === decision);
  return { valid, decision: body && body.decision === 'UNKNOWN_PRODUCT' ? 'UNKNOWN_PRODUCT' : decision };
}

export function setup() {
  // Resolve every supplied product in the authenticated tenant before measuring.
  // Preflight calls are tagged separately and excluded from all verify_* metrics.
  const seen = new Set();
  for (const input of inputs) {
    if (!seen.has(input.productId)) {
      const evidence = http.get(`${BASE_URL}/api/verify/log?productId=${encodeURIComponent(input.productId)}`,
        params('GET /api/verify/log [preflight]', 'preflight'));
      let body;
      try { body = evidence.json(); } catch (_) { body = null; }
      if (evidence.status !== 200 || !body || body.productId !== input.productId
          || typeof body.featureHash !== 'string' || !/^[0-9a-f]{64}$/i.test(body.featureHash)) {
        throw new Error('Preflight requires existing enrollment in the token tenant; no products were created');
      }
      seen.add(input.productId);
    }
    if (!responseContract(verify(input, 'preflight'), input).valid) {
      throw new Error('Preflight verification failed its HTTP/recorded-decision contract; inspect the local service');
    }
  }
}

export default function () {
  const input = inputs[execution.scenario.iterationInTest % inputs.length];
  started.add(1);
  const response = verify(input, 'measured');
  completed.add(1);
  const outcome = responseContract(response, input);
  check(response, {
    'verification returns HTTP 200': (value) => value.status === 200,
    'verification returns a recorded decision for the enrolled product': () => outcome.valid,
  }, { phase: 'measured' });
  failureRate.add(!outcome.valid);
  succeeded.add(outcome.valid ? 1 : 0);
  failed.add(outcome.valid ? 0 : 1);
  httpFailed.add(response.status === 200 ? 0 : 1);
  semanticFailed.add(response.status === 200 && !outcome.valid ? 1 : 0);
  rejected.add(response.status === 429 || response.status === 503 ? 1 : 0);
  outcomes.add(1, { decision: outcome.decision });
  // This is HTTP sending + waiting + receiving, matching http_req_duration;
  // it excludes connection setup and time waiting for an available generator VU.
  duration.add(response.timings.duration);
  if (outcome.valid) successfulDuration.add(response.timings.duration);
}

export function handleSummary(data) {
  const path = __ENV.BENCHMARK_REPORT || 'performance/results/reliability-summary.json';
  const report = {
    generatedAt: new Date().toISOString(),
    classification: 'Real-image pipeline test; not model-accuracy, production-capacity, or resilience certification',
    evidence: {
      commit: __ENV.BENCHMARK_COMMIT || 'UNRECORDED',
      machine: __ENV.BENCHMARK_MACHINE || 'UNRECORDED: record CPU, RAM, OS, resource limits and generator placement',
      datasetLabel: __ENV.BENCHMARK_DATASET_LABEL || 'sample/prototype dataset only',
      scenarioLabel: __ENV.BENCHMARK_SCENARIO_LABEL || 'steady-state',
      target: BASE_URL,
      configuredRatePerSecond: RATE,
      configuredDuration: DURATION,
      nominalOfferedIterationsForFullRun: RATE * DURATION_MS / 1000,
      requestTimeout: REQUEST_TIMEOUT,
      preAllocatedVUs: VUS,
      maxVUs: MAX_VUS,
      thresholds,
      inputSelection: 'Round robin by scenario iteration; one HTTP request per measured iteration',
      preflightVerificationRequests: inputs.length,
      preflightEvidenceRequests: new Set(inputs.map((input) => input.productId)).size,
      captures: inputs.map(({ productId, sha256, size, contentType, expectedDecision }) =>
        ({ productId, sha256, size, contentType, expectedDecision: expectedDecision || null })),
    },
    // Preserve k6's own schema, including dropped iterations, threshold outcomes,
    // HTTP error metrics and interrupted-run data; do not infer a global PASS.
    k6: data,
  };
  return {
    [path]: JSON.stringify(report, null, 2),
    stdout: `Saved qualification evidence to ${path}. Inspect started/completed/failed/dropped work and thresholds.\n`
      + 'This run does not establish model accuracy or production resilience.\n',
  };
}
