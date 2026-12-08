// Signed PayGuard API client for the full-stack journey.
// Same signing rules as tools/loadgen/payguard.mjs (the CLI used by chaos and load tooling). It lives here because
// Playwright's test loader can't import modules outside this project; keep the two in step (the journey fails if not).
import { createHash, createHmac, createPrivateKey, randomUUID, sign } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

/** The response fields the journey reads (contracts/openapi/public has the full schemas). */
export interface Payment {
  id: string;
  status: string;
  risk: { unscored: boolean };
}

export interface Balance {
  object: string;
  pending?: { currency: string; amount: number }[];
}

export interface ApiResponse<T> {
  status: number;
  /** The parsed JSON body; trust its type only for a 2xx status (errors carry the API error shape). */
  body: T;
}

/** sig = Base64(HMAC-SHA256(secret, METHOD\nPATH\nSORTED_QUERY\nts\nnonce\nhex(SHA-256(body)))) */
function authorization(keyId: string, secret: string, method: string, path: string, query: string | undefined, body: string | undefined): string {
  const ts = Math.floor(Date.now() / 1000);
  const nonce = randomUUID();
  const sortedQuery = query ? query.split('&').sort().join('&') : '';
  const bodyHash = createHash('sha256').update(body ?? '').digest('hex');
  const canonical = [method, path, sortedQuery, ts, nonce, bodyHash].join('\n');
  const sig = createHmac('sha256', Buffer.from(secret, 'utf8')).update(canonical).digest('base64');
  return `PG1-HMAC-SHA256 keyId=${keyId}, ts=${ts}, nonce=${nonce}, sig=${sig}`;
}

/** The generated local secrets (deploy/compose/.env, from tools/dev-keys.sh). */
export function devEnv(): Record<string, string> {
  const file = fileURLToPath(new URL('../../deploy/compose/.env', import.meta.url));
  const env: Record<string, string> = {};
  for (const line of readFileSync(file, 'utf8').split('\n')) {
    const i = line.indexOf('=');
    if (i > 0 && !line.startsWith('#')) env[line.slice(0, i)] = line.slice(i + 1).trim();
  }
  return env;
}

function pem(oneLine: string): string {
  const body = oneLine.replace(/-----(BEGIN|END) PRIVATE KEY-----/g, '').replace(/\s/g, '');
  return `-----BEGIN PRIVATE KEY-----\n${body.match(/.{1,64}/g)!.join('\n')}\n-----END PRIVATE KEY-----\n`;
}

const b64url = (b: string | Buffer): string => Buffer.from(b).toString('base64url');

/** ES256 JWS over the card attributes, as the PCI vault returns after tokenisation (ADR-0022 §5). */
function cardMetadata(token: string, vaultPrivateKeyPem: string): string {
  const key = createPrivateKey(pem(vaultPrivateKeyPem));
  const header = b64url(JSON.stringify({ alg: 'ES256', typ: 'JWT' }));
  const claims = b64url(JSON.stringify({
    iss: 'local-vault', token, exp: Math.floor(Date.now() / 1000) + 3600,
    brand: 'visa', bin: '424242', last4: '4242', exp_month: 12, exp_year: 2030, country: 'IN', funding: 'credit',
    fingerprint: createHash('sha256').update(`fp:${token}`).digest('hex').slice(0, 32),
  }));
  const signature = sign('sha256', Buffer.from(`${header}.${claims}`), { key, dsaEncoding: 'ieee-p1363' });
  return `${header}.${claims}.${b64url(signature)}`;
}

/** A distinct shopper IP per payment, so velocity rules see one shopper, not a card-testing burst. */
function shopperIp(token: string): string {
  const b = createHash('sha256').update(`ip:${token}`).digest();
  return `${[34, 52, 103, 122, 157][b[0] % 5]}.${b[1]}.${b[2]}.${1 + (b[3] % 254)}`;
}

export async function call<T>(base: string, keyId: string, secret: string, method: 'GET' | 'POST', path: string, body?: string): Promise<ApiResponse<T>> {
  const [p, q] = path.split('?');
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Authorization: authorization(keyId, secret, method, p, q, body),
  };
  if (method === 'POST') headers['Idempotency-Key'] = randomUUID();
  const res = await fetch(base + path, { method, headers, body: method === 'GET' ? undefined : body ?? '' });
  const text = await res.text();
  let json: unknown;
  try { json = JSON.parse(text); } catch { json = { raw: text }; }
  return { status: res.status, body: json as T };
}

export async function createPayment(base: string, keyId: string, secret: string, vaultKey: string, amount = 2500): Promise<ApiResponse<Payment>> {
  const token = `tok_${randomUUID().replace(/-/g, '')}`;
  const body = JSON.stringify({
    amount, currency: 'INR', capture_method: 'automatic',
    payment_method: { type: 'card', token, token_metadata: cardMetadata(token, vaultKey) },
    customer: { email: `shopper+${token.slice(-6)}@example.com` },
    device: { ip_address: shopperIp(token), device_id: `dev-${token.slice(-6)}`, user_agent: 'Mozilla/5.0 (payguard-e2e)' },
    billing_address: { country: 'IN' },
    metadata: { source: 'e2e-fullstack' },
  });
  return call<Payment>(base, keyId, secret, 'POST', '/v1/payments', body);
}
