// The breaker experiment, load half. scripts/breaker-experiment.ps1 runs it twice: breaker off, then on.
//
// While core banking is slow, payments keep arriving (POST /payments asks core banking about the debtor)
// and a second stream keeps reading one payment (GET /payments/{id} never asks core banking). If the slow
// dependency takes every request thread, the reads fail too, although they do not need it: that is a
// cascading failure. A third stream samples how many of the 40 request threads are busy.
//
// Every number is measured on the caller's side, the way a client would see it.
import http from 'k6/http';
import exec from 'k6/execution';
import { Rate, Trend } from 'k6/metrics';

const API = 'http://payments:8080';
const MANAGEMENT = 'http://payments:9091';   // its own small server: still answers when the API is saturated
const CORE_BANKING = 'http://core-banking:8099';

const MODE = __ENV.MODE || 'unknown';                       // "off" or "on": the breaker setting under test
const RUN = __ENV.RUN || String(Date.now());                // keeps idempotency keys unique per run
const TOKEN = __ENV.TOKEN;                                  // a writer token from Keycloak
const DURATION = __ENV.DURATION || '60s';
const POST_RATE = Number(__ENV.POST_RATE || 20);            // payments per second
const GET_RATE = Number(__ENV.GET_RATE || 5);               // reads per second
const CORE_DELAY_MS = Number(__ENV.CORE_DELAY_MS || 3000);  // core banking's answer time during the test
const CLIENT_TIMEOUT = '10s';                               // a caller gives up after 10 s: an error

const postMillis = new Trend('post_ms', true);
const getMillis = new Trend('get_ms', true);
const postErrors = new Rate('post_errors');
const getErrors = new Rate('get_errors');
const busyThreads = new Trend('busy_threads');

export const options = {
  scenarios: {
    // Arrival rate, not a fixed number of users: new requests keep coming whether or not old ones are
    // answered, as with real clients. Enough virtual users are created up front for every request to wait
    // the full 10 s (20 per second x 10 s = 200): creating them mid-test is slow, and k6 would skip requests.
    payments: { executor: 'constant-arrival-rate', exec: 'submit', rate: POST_RATE, timeUnit: '1s',
                duration: DURATION, preAllocatedVUs: POST_RATE * 11, maxVUs: POST_RATE * 12 },
    reads:    { executor: 'constant-arrival-rate', exec: 'read', rate: GET_RATE, timeUnit: '1s',
                duration: DURATION, preAllocatedVUs: GET_RATE * 11, maxVUs: GET_RATE * 12 },
    threads:  { executor: 'constant-arrival-rate', exec: 'sampleThreads', rate: 2, timeUnit: '1s',
                duration: DURATION, preAllocatedVUs: 4, maxVUs: 4 },
  },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'max', 'count'],
};

/** Demo account n's IBAN, built like DemoData.frenchIban: a made-up bank 99999, branch 00001, RIB key. */
function frenchIban(n) {
  const bank = 99999;
  const branch = 1;
  const ribKey = 97 - ((89 * bank + 15 * branch + 3 * n) % 97);
  const pad = (value, width) => String(value).padStart(width, '0');
  return `FR76${pad(bank, 5)}${pad(branch, 5)}${pad(n, 11)}${pad(ribKey, 2)}`;
}

function paymentBody(account) {
  return JSON.stringify({
    debtor: { name: 'Demo Customer', iban: frenchIban(account), bic: 'LEDGFRPPXXX' },
    creditor: { name: 'Bob Schmidt', iban: 'DE59999999990000001001', bic: 'TESTDEFFXXX' },
    instructedAmount: { value: '1.00', currency: 'EUR' },
    remittanceInformation: `breaker experiment ${RUN}`,
  });
}

function headers(idempotencyKey) {
  const h = { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/json' };
  if (idempotencyKey) h['Idempotency-Key'] = idempotencyKey;
  return h;
}

function setChaos(delayMs, jitterMs, failureRate) {
  const res = http.put(`${CORE_BANKING}/admin/chaos`, JSON.stringify({ delayMs, jitterMs, failureRate }),
    { headers: { 'Content-Type': 'application/json' } });
  if (res.status !== 200) throw new Error(`could not set core banking chaos: HTTP ${res.status}`);
}

export function setup() {
  if (!TOKEN) throw new Error('TOKEN is not set');
  setChaos(20, 10, 0); // healthy, to create the payment the readers will read
  const res = http.post(`${API}/payments`, paymentBody(1), { headers: headers(`exp-${RUN}-setup`) });
  if (res.status !== 201 && res.status !== 202) throw new Error(`setup payment: HTTP ${res.status} ${res.body}`);
  setChaos(CORE_DELAY_MS, 0, 0); // now core banking answers in 3 s: after our 2 s timeout
  return { paymentId: res.json('paymentId') };
}

export function submit() {
  const n = exec.scenario.iterationInTest;
  const account = 1 + (n % 35); // demo accounts 1 to 35: EUR, open, well funded
  const started = Date.now();
  const res = http.post(`${API}/payments`, paymentBody(account),
    { headers: headers(`exp-${RUN}-${n}`), timeout: CLIENT_TIMEOUT, tags: { name: 'POST /payments' } });
  postMillis.add(Date.now() - started); // includes time spent waiting for a thread, and timeouts
  postErrors.add(res.status !== 201 && res.status !== 202);
}

export function read(data) {
  const started = Date.now();
  const res = http.get(`${API}/payments/${data.paymentId}`,
    { headers: headers(null), timeout: CLIENT_TIMEOUT, tags: { name: 'GET /payments/{id}' } });
  getMillis.add(Date.now() - started);
  getErrors.add(res.status !== 200);
}

export function sampleThreads() {
  const res = http.get(`${MANAGEMENT}/actuator/prometheus`, { timeout: '5s', tags: { name: 'metrics' } });
  const match = /tomcat_threads_busy_threads\{[^}]*name="http-nio-8080"[^}]*\} ([0-9.eE+-]+)/.exec(res.body || '');
  if (match) busyThreads.add(Number(match[1]));
}

export function teardown() {
  setChaos(20, 10, 0); // core banking is healthy again
}

export function handleSummary(data) {
  const value = (metric, stat) => {
    const m = data.metrics[metric];
    return m && m.values[stat] !== undefined ? m.values[stat] : 0;
  };
  const result = {
    mode: MODE,
    run: RUN,
    duration: DURATION,
    postsPerSecond: POST_RATE,
    readsPerSecond: GET_RATE,
    coreBankingDelayMs: CORE_DELAY_MS,
    posts: {
      sent: value('post_errors', 'passes') + value('post_errors', 'fails'),
      errors: value('post_errors', 'passes'),
      errorRate: value('post_errors', 'rate'),
      medianMs: value('post_ms', 'med'),
      p95Ms: value('post_ms', 'p(95)'),
      maxMs: value('post_ms', 'max'),
    },
    reads: {
      sent: value('get_errors', 'passes') + value('get_errors', 'fails'),
      errors: value('get_errors', 'passes'),
      errorRate: value('get_errors', 'rate'),
      medianMs: value('get_ms', 'med'),
      p95Ms: value('get_ms', 'p(95)'),
      maxMs: value('get_ms', 'max'),
    },
    busyThreads: {
      samples: value('busy_threads', 'count'),
      average: value('busy_threads', 'avg'),
      median: value('busy_threads', 'med'),
      max: value('busy_threads', 'max'),
    },
    droppedIterations: value('dropped_iterations', 'count'),
  };
  const r = result;
  const line = (label, s) => `  ${label.padEnd(26)} sent ${s.sent}, errors ${s.errors} (${(100 * s.errorRate).toFixed(1)} %), `
    + `median ${s.medianMs.toFixed(0)} ms, p95 ${s.p95Ms.toFixed(0)} ms, max ${s.maxMs.toFixed(0)} ms\n`;
  const text = `\nbreaker ${MODE}: ${DURATION} at ${POST_RATE} payments/s + ${GET_RATE} reads/s, core banking answering in ${CORE_DELAY_MS} ms\n`
    + line('POST /payments', r.posts)
    + line('GET /payments/{id}', r.reads)
    + `  busy request threads       average ${r.busyThreads.average.toFixed(1)}, median ${r.busyThreads.median.toFixed(0)}, `
    + `max ${r.busyThreads.max.toFixed(0)} (${r.busyThreads.samples} samples)\n`
    + `  dropped iterations         ${r.droppedIterations}\n`;
  return { [`/results/breaker-${MODE}.json`]: JSON.stringify(result, null, 2), stdout: text };
}
