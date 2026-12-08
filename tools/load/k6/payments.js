// Payment API load test (requirements N1-N3: 5,000 creates/s peak, p99 < 300 ms excluding the acquirer).
// Signed exactly like a merchant integration (HMAC) with pre-signed vault card metadata.
//
//   node tools/loadgen/payguard.mjs pool --count 20000 > tools/load/k6/card-pool.json
//   docker run --rm --network payguard_default -v "$PWD/tools/load/k6:/scripts" grafana/k6:0.57.0 run \
//     -e BASE_URL=http://dashboard:8080 -e KEY_ID=pk_test_... -e KEY_SECRET=sk_... -e RATE=50 -e DURATION=60s /scripts/payments.js
import crypto from 'k6/crypto';
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { Counter, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:8088';
const KEY_ID = __ENV.KEY_ID;
const SECRET = __ENV.KEY_SECRET;
const RATE = Number(__ENV.RATE || 50);
const pool = new SharedArray('cards', () => JSON.parse(open('./card-pool.json')));

const fallbackDecisions = new Counter('payguard_fallback_decisions');
const createLatency = new Trend('payguard_create_ms', true);

export const options = {
  scenarios: {
    creates: {
      executor: 'constant-arrival-rate',   // open model: arrivals don't slow down when the system does
      rate: RATE,
      timeUnit: '1s',
      duration: __ENV.DURATION || '60s',
      preAllocatedVUs: Math.max(20, RATE * 2),
      maxVUs: Math.max(100, RATE * 10),
    },
    reads: {
      executor: 'constant-arrival-rate',
      rate: Math.max(1, Math.round(RATE / 5)),
      timeUnit: '1s',
      duration: __ENV.DURATION || '60s',
      preAllocatedVUs: 10,
      maxVUs: 50,
      exec: 'listPayments',
    },
  },
  thresholds: {
    'http_req_failed{scenario:creates}': ['rate<0.001'],        // 99.9% success (SLO 99.95% at the LB)
    'payguard_create_ms': ['p(99)<300', 'p(95)<150'],
    'checks{check:captured}': ['rate>0.99'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

function hex(buffer) {
  return crypto.sha256(buffer, 'hex');
}

function authorization(method, path, query, body) {
  const ts = Math.floor(Date.now() / 1000);
  const nonce = `${__VU}-${__ITER}-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`; // 16-64 chars [A-Za-z0-9-]
  const sortedQuery = query ? query.split('&').sort().join('&') : '';
  const canonical = [method, path, sortedQuery, ts, nonce, hex(body || '')].join('\n');
  const sig = crypto.hmac('sha256', SECRET, canonical, 'base64');
  return `PG1-HMAC-SHA256 keyId=${KEY_ID}, ts=${ts}, nonce=${nonce}, sig=${sig}`;
}

/**
 * One card = one shopper: the device, IP and email derive from the card token, so velocity rules see ordinary
 * shoppers. Reusing a device or IP across cards looks like card testing and is (correctly) declined.
 */
function shopper(token) {
  const h = crypto.sha256(`shopper:${token}`, 'hex');
  const b = (i) => parseInt(h.slice(i * 2, i * 2 + 2), 16);
  return {
    ip: `${[34, 52, 103, 122, 157][b(0) % 5]}.${b(1)}.${b(2)}.${1 + (b(3) % 254)}`,
    device: `k6-${h.slice(8, 24)}`,
    email: `k6+${h.slice(24, 36)}@example.com`,
  };
}

export default function createPayment() {
  const card = pool[exec.scenario.iterationInTest % pool.length]; // unique per iteration until the pool wraps
  const who = shopper(card.token);
  const body = JSON.stringify({
    amount: 500 + ((__VU * 31 + __ITER) % 50000),
    currency: 'INR',
    capture_method: 'automatic',
    payment_method: { type: 'card', token: card.token, token_metadata: card.metadata },
    customer: { email: who.email },
    device: { ip_address: who.ip, device_id: who.device, user_agent: 'k6' },
    billing_address: { country: 'IN' },
  });
  const res = http.post(`${BASE}/v1/payments`, body, {
    headers: {
      'Content-Type': 'application/json',
      Authorization: authorization('POST', '/v1/payments', '', body),
      'Idempotency-Key': `k6-${__VU}-${__ITER}-${Date.now()}`,
    },
    tags: { name: 'POST /v1/payments' },
  });
  createLatency.add(res.timings.duration);
  const json = res.status === 201 ? res.json() : null;
  check(res, {
    created: (r) => r.status === 201,
    captured: () => json !== null && json.status === 'captured',
  });
  if (json && json.risk && json.risk.unscored) fallbackDecisions.add(1);
}

export function listPayments() {
  const query = 'limit=20';
  const res = http.get(`${BASE}/v1/payments?${query}`, {
    headers: { Authorization: authorization('GET', '/v1/payments', query, '') },
    tags: { name: 'GET /v1/payments' },
  });
  check(res, { listed: (r) => r.status === 200 });
}
