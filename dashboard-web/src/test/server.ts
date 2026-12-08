import { http, HttpResponse } from 'msw';
import { setupServer } from 'msw/node';
import * as f from './fixtures';

const API = '/dashboard/v1';

/** Default happy-path API; tests override single handlers with server.use(...). */
export const handlers = [
  http.get(`${API}/me`, () => HttpResponse.json(f.merchantAdmin)),
  http.get(`${API}/analytics/summary`, () => HttpResponse.json(f.summary)),
  http.get(`${API}/analytics/timeseries`, () => HttpResponse.json(f.timeseries)),
  http.get(`${API}/analytics/breakdown`, () => HttpResponse.json(f.breakdown)),
  http.get(`${API}/analytics/fraud-alerts`, () => HttpResponse.json(f.alerts)),
  http.get(`${API}/analytics/transactions`, ({ request }) =>
    HttpResponse.json(new URL(request.url).searchParams.get('cursor') === 'c2' ? f.transactionsPage2 : f.transactionsPage1)),
  http.get(`${API}/merchant/settings`, () => HttpResponse.json(f.settings)),
  http.get(`${API}/merchant/api-keys`, () => HttpResponse.json(f.apiKeys)),
  http.get(`${API}/merchant/webhook-endpoints`, () => HttpResponse.json(f.endpoints)),
  http.get(`${API}/merchant/webhook-endpoints/:id/deliveries`, () => HttpResponse.json(f.deliveries)),
  http.get(`${API}/reviews`, () => HttpResponse.json(f.reviewQueue)),
];

export const server = setupServer(...handlers);

export function problem(status: number, code: string, detail = code) {
  return HttpResponse.json({ type: `https://docs.payguard.example/errors/${code}`, title: code, status, code, detail, request_id: 'req_test' },
    { status, headers: { 'Content-Type': 'application/problem+json' } });
}
