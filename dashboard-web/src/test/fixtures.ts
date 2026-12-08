// Contract-shaped fixtures (typed against src/shared/api/types.ts, which mirrors dashboard-v1.yaml).
import type {
  ApiKey, Breakdown, FraudAlert, LiveFrame, Me, MerchantSettings, Page, Summary, Timeseries, TransactionRow, WebhookDelivery, WebhookEndpoint,
} from '../shared/api/types';

export const MERCHANT_ID = '0193a1b2-0000-7000-8000-0000000000aa';

export const merchantAdmin: Me = {
  user_id: 'user-1', name: 'Asha Admin', email: 'asha@acme.example', roles: ['MERCHANT_ADMIN'],
  merchants: [{ merchant_id: MERCHANT_ID, display_name: 'Acme', role: 'MERCHANT_ADMIN' }],
};

export const opsAnalyst: Me = { user_id: 'ops-1', name: 'Olu Ops', email: 'olu@payguard.example', roles: ['OPS_ANALYST'], merchants: [] };

export const summary: Summary = {
  currency: 'INR', attempts: 1250, approved: 1100, declined: 150, fraud_declined: 40, approval_rate: 0.88,
  captured_amount: 12_345_600, refunded_amount: 45_000, average_ticket: 11_223, unscored: 3, as_of: '2026-12-05T10:15:00Z',
};

export const timeseries: Timeseries = {
  bucket: 'hour', currency: 'INR',
  timestamps: ['2026-12-05T08:00:00Z', '2026-12-05T09:00:00Z', '2026-12-05T10:00:00Z'],
  series: { attempts: [400, 450, 400], approval_rate: [0.9, 0.87, null] },
};

export const breakdown: Breakdown = {
  dimension: 'ip_country',
  rows: [{ key: 'IN', attempts: 1000, approved: 900, approval_rate: 0.9, captured_amount: 9_000_000 }],
  other: { key: 'other', attempts: 250, approved: 200, approval_rate: 0.8, captured_amount: 3_345_600 },
};

export const alerts: FraudAlert[] = [
  { payment_id: 'pay_0193a1b200007000800000000000a003', merchant_id: MERCHANT_ID, decision: 'decline', score: 93,
    reasons: ['velocity_cards_per_ip_10m'], amount: 900_000, currency: 'INR', decided_at: '2026-12-05T10:10:00Z' },
];

export function tx(n: number): TransactionRow {
  return {
    payment_id: `pay_${n.toString(16).padStart(32, '0')}`, merchant_id: MERCHANT_ID, status: n % 5 === 0 ? 'declined' : 'captured',
    amount: 1000 + n, currency: 'INR', card_brand: 'visa', ip_country: 'IN', device_type: 'mobile', fraud_decision: 'approve',
    fraud_score: n % 100, decline_code: null, created_at: '2026-12-05T10:00:00Z',
  };
}

export const transactionsPage1: Page<TransactionRow> = { data: Array.from({ length: 100 }, (_, i) => tx(i + 1)), next_cursor: 'c2' };
export const transactionsPage2: Page<TransactionRow> = { data: Array.from({ length: 30 }, (_, i) => tx(i + 101)), next_cursor: null };

export const settings: MerchantSettings = {
  merchant_id: MERCHANT_ID, display_name: 'Acme', country: 'IN', default_currency: 'INR', status: 'active',
  fraud_policy: { fallback_mode: 'threshold', fallback_threshold: 20_000, review_score: 60, decline_score: 85 },
  payouts_enabled: false, version: '3',
};

export const apiKeys: ApiKey[] = [
  { key_id: 'pk_test_AbCdEfGhIjKlMnOpQrStUvWx', mode: 'test', scopes: ['read'], status: 'active', secret_hint: 'x9Q2',
    description: 'reporting', created_at: '2026-12-01T09:00:00Z', expires_at: null },
];

export const endpoints: WebhookEndpoint[] = [
  { endpoint_id: '0193a1b2-0000-7000-8000-00000000e001', url: 'https://hooks.acme.example/payguard', enabled_events: ['*'],
    status: 'enabled', description: null, created_at: '2026-12-01T09:00:00Z' },
];

export const deliveries: Page<WebhookDelivery> = {
  data: [{ delivery_id: '0193a1b2-0000-7000-8000-00000000d001', event_id: 'evt_1', event_type: 'payment.captured', status: 'exhausted',
    attempt_count: 9, next_attempt_at: null, last_http_status: 500, last_error_code: null, created_at: '2026-12-02T09:00:00Z' }],
  next_cursor: null,
};

export const reviewQueue: Page<TransactionRow> = { data: [{ ...tx(7), status: 'requires_review', fraud_decision: 'review', fraud_score: 72 }], next_cursor: null };

export function frame(attempts: number, at = '2026-12-05T10:00:00.500Z'): LiveFrame {
  return {
    window_start: new Date(new Date(at).getTime() - 500).toISOString(), window_end: at,
    counters: { attempts, approved: attempts - 1, declined: 1, fraud_declined: 1, captured_amount: attempts * 1000, currency: 'INR' },
    sample: [tx(1)], sampled: attempts > 50,
  };
}
