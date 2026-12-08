// Dashboard analytics load (requirement N5 and A9: 200 queries/s peak, p95 < 2 s).
// Uses a dashboard session from a real login: copy the PG_SESSION cookie from the browser (dev tools) into SESSION.
//   docker run --rm --network payguard_default -v "$PWD/tools/load/k6:/scripts" grafana/k6:0.57.0 run \
//     -e BASE_URL=http://dashboard:8080 -e SESSION=... -e RATE=20 /scripts/analytics.js
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE_URL || 'http://localhost:8088';
const RATE = Number(__ENV.RATE || 20);

export const options = {
  scenarios: {
    dashboard: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: __ENV.DURATION || '60s',
      preAllocatedVUs: Math.max(10, RATE),
      maxVUs: Math.max(50, RATE * 5),
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    'http_req_duration{kind:analytics}': ['p(95)<2000'],
  },
};

function range(days) {
  const to = new Date(Math.floor(Date.now() / 60000) * 60000 + 60000);
  return `from=${new Date(to.getTime() - days * 86400000).toISOString()}&to=${to.toISOString()}`;
}

const QUERIES = [
  () => `/dashboard/v1/analytics/summary?${range(1)}`,
  () => `/dashboard/v1/analytics/summary?${range(30)}`,
  () => `/dashboard/v1/analytics/timeseries?${range(7)}&metrics=attempts,approval_rate&max_points=600`,
  () => `/dashboard/v1/analytics/breakdown?${range(30)}&dimension=ip_country`,
  () => `/dashboard/v1/analytics/transactions?${range(30)}&limit=100`,
  () => `/dashboard/v1/analytics/fraud-alerts?limit=20`,
];

export default function () {
  const res = http.get(`${BASE}${QUERIES[(__VU + __ITER) % QUERIES.length]()}`, {
    cookies: { PG_SESSION: __ENV.SESSION },
    tags: { kind: 'analytics' },
  });
  check(res, { ok: (r) => r.status === 200 });
}
