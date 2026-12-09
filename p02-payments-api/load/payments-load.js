// The load test of POST /payments: the latency callers see at a steady, moderate rate, on a laptop.
// scripts/load-test.ps1 runs it inside the Compose network (the k6 service) and writes results/load-test.*.
//
// Two phases, both at a constant arrival rate (a request starts on schedule whether or not the earlier
// ones have been answered, as with real clients):
//   warm-up   20 s at 10 payments/s: the JVM compiles the hot code paths, pools open their connections.
//             Not reported: a cold JVM measures the JIT compiler, not the service.
//   measured  60 s at RATE payments/s (50 by default): the numbers in the README.
// Each payment comes from one of 35 funded demo accounts in turn, has its own idempotency key, and goes
// to a healthy core banking (20 to 30 ms per answer). Every number is measured on the caller's side.
import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const API = 'http://payments:8080';
const CORE_BANKING = 'http://core-banking:8099';

const TOKEN = __ENV.TOKEN;                    // a writer token from Keycloak, passed in the environment
const RUN = __ENV.RUN || String(Date.now());  // keeps idempotency keys unique per run, and labels its payments
const RATE = Number(__ENV.RATE || 50);        // payments per second in the measured phase
const DURATION = __ENV.DURATION || '60s';

const booked = new Counter('booked');                  // 201: checked by core banking and booked
const waiting = new Counter('accepted_waiting');       // 202: stored, finished later by the catch-up job

export const options = {
  scenarios: {
    warmup: { executor: 'constant-arrival-rate', rate: 10, timeUnit: '1s', duration: '20s',
              preAllocatedVUs: 20, maxVUs: 50, tags: { phase: 'warmup' } },
    measured: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
                startTime: '20s', preAllocatedVUs: RATE, maxVUs: RATE * 4, tags: { phase: 'measured' } },
  },
  // Thresholds on the measured phase only. Besides pass/fail, they make k6 report that phase on its own.
  thresholds: {
    'http_req_duration{phase:measured}': ['p(95)<500'],
    'http_req_failed{phase:measured}': ['rate<0.01'],
    'checks{phase:measured}': ['rate>0.99'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
};

/** Demo account n's IBAN, built like DemoData.frenchIban: a made-up bank 99999, branch 00001, RIB key. */
function frenchIban(n) {
  const bank = 99999;
  const branch = 1;
  const ribKey = 97 - ((89 * bank + 15 * branch + 3 * n) % 97);
  const pad = (value, width) => String(value).padStart(width, '0');
  return `FR76${pad(bank, 5)}${pad(branch, 5)}${pad(n, 11)}${pad(ribKey, 2)}`;
}

export function setup() {
  if (!TOKEN) throw new Error('TOKEN is not set');
  // A healthy core banking, whatever an earlier experiment left behind.
  const chaos = http.put(`${CORE_BANKING}/admin/chaos`, JSON.stringify({ delayMs: 20, jitterMs: 10, failureRate: 0 }),
    { headers: { 'Content-Type': 'application/json' } });
  if (chaos.status !== 200) throw new Error(`could not reset core banking chaos: HTTP ${chaos.status}`);
}

export default function () {
  const n = exec.scenario.iterationInTest;
  const phase = exec.scenario.name;
  const body = JSON.stringify({
    debtor: { name: 'Demo Customer', iban: frenchIban(1 + (n % 35)), bic: 'LEDGFRPPXXX' },
    creditor: { name: 'Bob Schmidt', iban: 'DE59999999990000001001', bic: 'TESTDEFFXXX' },
    instructedAmount: { value: '1.00', currency: 'EUR' },
    remittanceInformation: `load test ${RUN}`,
  });
  const res = http.post(`${API}/payments`, body, {
    headers: { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/json',
               'Idempotency-Key': `load-${RUN}-${phase}-${n}` },
    timeout: '10s',
    tags: { name: 'POST /payments' },
  });
  check(res, { 'booked (201) or accepted (202)': (r) => r.status === 201 || r.status === 202 });
  if (res.status === 201) booked.add(1);
  if (res.status === 202) waiting.add(1);
}

export function handleSummary(data) {
  const metric = (name) => (data.metrics[name] ? data.metrics[name].values : {});
  const duration = metric('http_req_duration{phase:measured}');
  const failed = metric('http_req_failed{phase:measured}');
  const result = {
    run: RUN,
    rate: RATE,
    duration: DURATION,
    measured: {
      requests: duration.count || 0,
      failedRate: failed.rate || 0,
      avgMs: duration.avg, minMs: duration.min, medianMs: duration.med, p90Ms: duration['p(90)'],
      p95Ms: duration['p(95)'], p99Ms: duration['p(99)'], maxMs: duration.max,
    },
    allPhases: { booked: metric('booked').count || 0, acceptedWaiting: metric('accepted_waiting').count || 0 },
    droppedIterations: metric('dropped_iterations').count || 0,
    thresholdsPassed: Object.values(data.metrics).every((m) => !m.thresholds
      || Object.values(m.thresholds).every((t) => t.ok)),
  };
  const m = result.measured;
  const ms = (v) => `${v.toFixed(1)} ms`;
  const text = `\nPOST /payments, measured phase: ${DURATION} at ${RATE}/s after a 20 s warm-up at 10/s\n`
    + `  requests ${m.requests}, failed ${(100 * m.failedRate).toFixed(2)} %, dropped ${result.droppedIterations}\n`
    + `  latency  median ${ms(m.medianMs)}, p90 ${ms(m.p90Ms)}, p95 ${ms(m.p95Ms)}, p99 ${ms(m.p99Ms)}, `
    + `max ${ms(m.maxMs)}\n`
    + `  answers (both phases): ${result.allPhases.booked} booked (201), ${result.allPhases.acceptedWaiting} `
    + `accepted and waiting (202)\n`
    + `  thresholds (p95 < 500 ms, < 1 % failed): ${result.thresholdsPassed ? 'passed' : 'FAILED'}\n`;
  return { '/results/load-test.json': JSON.stringify(result, null, 2), stdout: text };
}
