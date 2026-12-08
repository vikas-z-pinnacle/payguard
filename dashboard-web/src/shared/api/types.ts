// Shapes of contracts/openapi/dashboard/dashboard-v1.yaml (the BFF contract). Keep in sync with the spec;
// MSW fixtures in src/test are typed against these, so drift fails the build.

export type Role = 'PLATFORM_ADMIN' | 'OPS_ANALYST' | 'MERCHANT_ADMIN' | 'MERCHANT_DEVELOPER' | 'MERCHANT_ANALYST';

export interface Me {
  user_id: string;
  name: string;
  email: string;
  roles: Role[];
  merchants: { merchant_id: string; display_name: string; role: Role }[];
}

export type Metric =
  | 'attempts' | 'approved' | 'declined' | 'fraud_declined' | 'approval_rate' | 'fraud_decline_rate'
  | 'captured_amount' | 'refunded_amount' | 'average_ticket' | 'average_fraud_score' | 'unscored';

export interface Summary {
  currency: string;
  attempts: number;
  approved: number;
  declined: number;
  fraud_declined: number;
  approval_rate: number;
  captured_amount: number;
  refunded_amount: number;
  average_ticket: number;
  unscored: number;
  as_of: string;
}

export interface Timeseries {
  bucket: 'minute' | 'five_minutes' | 'hour' | 'day';
  currency: string;
  timestamps: string[];
  series: Partial<Record<Metric, (number | null)[]>>;
}

export interface BreakdownRow {
  key: string;
  attempts: number;
  approved: number;
  approval_rate: number;
  captured_amount: number;
}

export interface Breakdown {
  dimension: string;
  rows: BreakdownRow[];
  other: BreakdownRow;
}

export interface TransactionRow {
  payment_id: string;
  merchant_id: string;
  status: string;
  amount: number;
  amount_captured?: number;
  amount_refunded?: number;
  currency: string;
  card_brand?: string;
  ip_country?: string;
  device_type?: string;
  fraud_decision?: string;
  fraud_score?: number;
  decline_code?: string | null;
  created_at: string;
}

export interface Page<T> {
  data: T[];
  next_cursor: string | null;
}

export interface FraudAlert {
  payment_id: string;
  merchant_id: string;
  decision: 'approve' | 'review' | 'decline';
  score: number;
  reasons: string[];
  degraded?: boolean;
  amount: number;
  currency: string;
  decided_at: string;
}

export interface LiveFrame {
  window_start: string;
  window_end: string;
  counters: { attempts: number; approved: number; declined: number; fraud_declined: number; captured_amount: number; currency: string };
  sample: TransactionRow[];
  sampled?: boolean;
}

export type FallbackMode = 'threshold' | 'allow_all' | 'decline_all';

export interface FraudPolicy {
  fallback_mode: FallbackMode;
  fallback_threshold: number;
  review_score: number;
  decline_score: number;
}

export interface MerchantSettings {
  merchant_id: string;
  display_name: string;
  country: string;
  default_currency: string;
  status: 'active' | 'suspended' | 'frozen' | 'closed';
  fraud_policy: FraudPolicy;
  payouts_enabled: boolean;
  version: string;
}

export type Scope = 'payments:write' | 'refunds:write' | 'payouts:write' | 'read';

export interface ApiKey {
  key_id: string;
  mode: 'live' | 'test';
  scopes: Scope[];
  status: 'active' | 'revoked' | 'expired';
  secret_hint: string;
  description?: string | null;
  created_at: string;
  expires_at?: string | null;
}

export interface CreatedApiKey extends ApiKey {
  secret: string;
}

export interface WebhookEndpoint {
  endpoint_id: string;
  url: string;
  enabled_events: string[];
  status: 'enabled' | 'disabled' | 'disabled_failing';
  description?: string | null;
  created_at: string;
}

export interface CreatedWebhookEndpoint extends WebhookEndpoint {
  signing_secret: string;
}

export interface WebhookDelivery {
  delivery_id: string;
  event_id: string;
  event_type: string;
  status: string;
  attempt_count: number;
  next_attempt_at?: string | null;
  last_http_status?: number | null;
  last_error_code?: string | null;
  created_at: string;
}

export interface Problem {
  type: string;
  title: string;
  status: number;
  code: string;
  detail?: string;
  request_id?: string;
}

export const WEBHOOK_EVENT_TYPES = [
  'payment.authorized', 'payment.requires_review', 'payment.declined', 'payment.failed', 'payment.captured',
  'payment.canceled', 'payment.reversed', 'refund.succeeded', 'refund.failed',
  'payout.pending', 'payout.paid', 'payout.failed', 'payout.canceled',
] as const;
