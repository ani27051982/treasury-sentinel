// Author: Animesh Kumar Dubey
// Payment events at a steady rate and then at three times that rate, while eight people work in the
// console. run_load.py starts this and afterwards compares the counts with the database.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { uuidv4 } from './uuid.js';

const API = 'http://localhost:3000/api/v1';
const TOKENS = 'http://localhost:8083/realms/treasury/protocol/openid-connect/token';
const PEOPLE = JSON.parse(open('/results/people.json'));
const RUN = __ENV.RUN;
const seconds = (t) => parseInt(t, 10) * (t.endsWith('m') ? 60 : 1);
const WARMUP = __ENV.WARMUP || '30s';
const NORMAL = __ENV.NORMAL || '3m';
const PEAK = __ENV.PEAK || '1m';
const RATE = 100;

const sent = new Counter('events_sent');
const other = new Counter('unplanned_answers');
const repeats = new Counter('repeats');
const normal = new Trend('normal_ms', true);
const peak = new Trend('peak_ms', true);
const people = new Trend('people_ms', true);

const at = (start, rate, duration, stage) => ({
  executor: 'constant-arrival-rate',
  startTime: `${start}s`,
  rate,
  timeUnit: '1s',
  duration,
  preAllocatedVUs: 60,
  maxVUs: 800,
  exec: 'event',
  env: { STAGE: stage },
});
const whole = seconds(WARMUP) + seconds(NORMAL) + seconds(PEAK);
export const options = {
  scenarios: {
    // A JVM is slow in its first seconds, so they are not measured.
    warmup: at(0, RATE / 2, WARMUP, 'warmup'),
    normal: at(seconds(WARMUP), RATE, NORMAL, 'normal'),
    peak: at(seconds(WARMUP) + seconds(NORMAL), RATE * 3, PEAK, 'peak'),
    console: { executor: 'constant-vus', vus: PEOPLE.length, duration: `${whole}s`, exec: 'person', gracefulStop: '5s' },
  },
  thresholds: {
    normal_ms: ['p(95)<300'],
    peak_ms: ['p(95)<2500'],
    people_ms: ['p(95)<1500'],
    unplanned_answers: ['count==0'],
    dropped_iterations: ['count<300'],
    repeats: ['count<1000'],
  },
};

let session = { since: 0 };
function machine(tenant) {
  if (Date.now() - session.since > 200000) {
    const body = { grant_type: 'client_credentials', client_id: `${tenant}-payments`, client_secret: `local-${tenant}-secret` };
    session = { token: http.post(TOKENS, body, { tags: { name: 'token' } }).json('access_token'), since: Date.now() };
  }
  return session.token;
}
function human() {
  if (Date.now() - session.since > 200000) {
    const refresh = session.refresh || PEOPLE[(__VU - 1) % PEOPLE.length].refresh;
    const answer = http.post(TOKENS, { grant_type: 'refresh_token', client_id: 'treasury-console', refresh_token: refresh }, { tags: { name: 'token' } });
    if (answer.status !== 200) throw new Error(`Signing in again failed: ${answer.status} ${answer.body}`);
    session = { token: answer.json('access_token'), refresh: answer.json('refresh_token'), since: Date.now() };
  }
  return session.token;
}

export function event() {
  const tenant = __VU % 2 ? 'aurora' : 'borealis';
  const account = tenant === 'aurora' ? 'DEMO-AUR-operations-eur' : 'DEMO-BOR-main-eur';
  // Many accounts, each with its own few suppliers, as at a real company. A few accounts paying all
  // the time to shared receivers would be held, nearly every payment, and rightly so.
  const from = Math.floor(Math.random() * 3000);
  const body = {
    accountId: `${account}-load-${from}`,
    rail: 'SWIFT',
    amount: Math.round(100 + Math.random() * 9000) + 0.35,
    currency: 'EUR',
    beneficiaryAccount: `DEMODE${String(from * 10 + Math.floor(Math.random() * 3)).padStart(12, '0')}`,
    beneficiaryCountry: 'DE',
    purpose: RUN,
    requestedAt: new Date().toISOString(),
  };
  const headers = { Authorization: `Bearer ${machine(tenant)}`, 'Content-Type': 'application/json', 'Idempotency-Key': `load-${uuidv4()}` };
  let answer = http.post(`${API}/payment-events`, JSON.stringify(body), { headers, tags: { name: 'event' } });
  if (__ENV.STAGE !== 'warmup') (__ENV.STAGE === 'peak' ? peak : normal).add(answer.timings.duration);
  // A sender that is told to come back does so, with the same key. The database shows that this makes no
  // second payment, also when the first answer was lost.
  for (let again = 0; again < 5 && (answer.status === 429 || answer.status === 503); again++) {
    repeats.add(1);
    sleep(1 + again);
    answer = http.post(`${API}/payment-events`, JSON.stringify(body), { headers, tags: { name: 'event' } });
  }
  if (check(answer, { taken: (r) => r.status === 202 })) sent.add(1);
  else {
    other.add(1);
    if (Math.random() < 0.05) console.error(`event: ${answer.status} ${String(answer.body).slice(0, 200)}`);
  }
}

export function person() {
  for (const path of ['/overview', '/cases?status=OPEN,PROPOSED', '/liquidity', '/models']) {
    const answer = http.get(`${API}${path}`, { headers: { Authorization: `Bearer ${human()}` }, tags: { name: path } });
    people.add(answer.timings.duration);
    if (!check(answer, { shown: (r) => r.status === 200 })) {
      other.add(1);
      console.error(`${path}: ${answer.status} ${String(answer.body).slice(0, 200)}`);
    }
  }
  sleep(2 + Math.random());
}

export function handleSummary(data) {
  const value = (name, stat) => (data.metrics[name] ? data.metrics[name].values[stat] : 0);
  const result = {
    sent: value('events_sent', 'count'),
    unplanned: value('unplanned_answers', 'count'),
    repeats: value('repeats', 'count'),
    dropped: value('dropped_iterations', 'count'),
    normal_median_ms: Math.round(value('normal_ms', 'med')),
    normal_p95_ms: Math.round(value('normal_ms', 'p(95)')),
    peak_p95_ms: Math.round(value('peak_ms', 'p(95)')),
    people_p95_ms: Math.round(value('people_ms', 'p(95)')),
  };
  return { stdout: `${JSON.stringify(result, null, 2)}\n`, '/results/summary.json': JSON.stringify(result) };
}
