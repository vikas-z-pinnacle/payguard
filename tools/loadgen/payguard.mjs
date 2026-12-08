#!/usr/bin/env node
// PayGuard API client for smoke, chaos and load tooling: HMAC request signing (public API spec) and
// vault-style signed card metadata (dev vault key from deploy/compose/.env). No dependencies.
//
//   node tools/loadgen/payguard.mjs payments --key pk_test_... --secret sk_... [--count 20] [--concurrency 4] [--amount 2500]
//   node tools/loadgen/payguard.mjs balance  --key ... --secret ...
//   node tools/loadgen/payguard.mjs pool     --count 5000 > tools/load/k6/card-pool.json     (pre-signed tokens for k6)
import { createHash, createHmac, createPrivateKey, randomUUID, sign } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '../..');

/** sig = Base64(HMAC-SHA256(secret, METHOD\nPATH\nSORTED_QUERY\nts\nnonce\nhex(SHA-256(body)))) */
export function authorization(keyId, secret, method, path, query, body, ts = Math.floor(Date.now() / 1000), nonce = randomUUID()) {
  const sortedQuery = query ? query.split('&').sort().join('&') : '';
  const bodyHash = createHash('sha256').update(body ?? '').digest('hex');
  const canonical = [method, path, sortedQuery, ts, nonce, bodyHash].join('\n');
  const sig = createHmac('sha256', Buffer.from(secret, 'utf8')).update(canonical).digest('base64');
  return `PG1-HMAC-SHA256 keyId=${keyId}, ts=${ts}, nonce=${nonce}, sig=${sig}`;
}

export function devEnv() {
  const env = {};
  for (const line of readFileSync(resolve(ROOT, 'deploy/compose/.env'), 'utf8').split('\n')) {
    const i = line.indexOf('=');
    if (i > 0 && !line.startsWith('#')) env[line.slice(0, i)] = line.slice(i + 1).trim();
  }
  return env;
}

function pem(oneLine) {
  const body = oneLine.replace(/-----(BEGIN|END) PRIVATE KEY-----/g, '').replace(/\s/g, '');
  return `-----BEGIN PRIVATE KEY-----\n${body.match(/.{1,64}/g).join('\n')}\n-----END PRIVATE KEY-----\n`;
}

const b64url = (b) => Buffer.from(b).toString('base64url');

/** ES256 JWS over the card attributes, as the PCI vault returns after tokenisation (ADR-0022 §5). */
export function cardMetadata(token, vaultPrivateKeyPem, overrides = {}) {
  const key = createPrivateKey(pem(vaultPrivateKeyPem));
  const header = b64url(JSON.stringify({ alg: 'ES256', typ: 'JWT' }));
  const claims = b64url(JSON.stringify({
    iss: 'local-vault', token, exp: Math.floor(Date.now() / 1000) + 3600,
    brand: 'visa', bin: '424242', last4: '4242', exp_month: 12, exp_year: 2030, country: 'IN', funding: 'credit',
    fingerprint: createHash('sha256').update(`fp:${token}`).digest('hex').slice(0, 32), ...overrides,
  }));
  const signature = sign('sha256', Buffer.from(`${header}.${claims}`), { key, dsaEncoding: 'ieee-p1363' });
  return `${header}.${claims}.${b64url(signature)}`;
}

/** A distinct shopper IP per payment (from the random token), so the "cards per IP" velocity rule sees realistic traffic. */
function shopperIp(token) {
  const b = createHash('sha256').update(`ip:${token}`).digest();
  return `${[34, 52, 103, 122, 157][b[0] % 5]}.${b[1]}.${b[2]}.${1 + (b[3] % 254)}`;
}

export function paymentBody(token, metadata, amount = 2500, currency = 'INR', capture = 'automatic') {
  return JSON.stringify({
    amount, currency, capture_method: capture,
    payment_method: { type: 'card', token, token_metadata: metadata },
    customer: { email: `shopper+${token.slice(-6)}@example.com` },
    device: { ip_address: shopperIp(token), device_id: `dev-${token.slice(-6)}`, user_agent: 'Mozilla/5.0 (payguard-loadgen)' },
    billing_address: { country: 'IN' },
    metadata: { source: 'loadgen' },
  });
}

export async function call(base, keyId, secret, method, path, body, extraHeaders = {}) {
  const [p, q] = path.split('?');
  const headers = { 'Content-Type': 'application/json', Authorization: authorization(keyId, secret, method, p, q, body), ...extraHeaders };
  if (method === 'POST') headers['Idempotency-Key'] ??= randomUUID();
  const res = await fetch(base + path, { method, headers, body: method === 'GET' ? undefined : body ?? '' });
  const text = await res.text();
  let json;
  try { json = JSON.parse(text); } catch { json = { raw: text }; }
  return { status: res.status, body: json, headers: res.headers };
}

export async function createPayment(base, keyId, secret, vaultKey, amount = 2500) {
  const token = `tok_${randomUUID().replace(/-/g, '')}`;
  return call(base, keyId, secret, 'POST', '/v1/payments', paymentBody(token, cardMetadata(token, vaultKey), amount));
}

// ---------------------------------------------------------------------------------------------------------- CLI

function args(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) if (argv[i].startsWith('--')) out[argv[i].slice(2)] = argv[i + 1]?.startsWith('--') ? 'true' : argv[++i];
  return out;
}

async function main() {
  const [command, ...rest] = process.argv.slice(2);
  const a = args(rest);
  const base = a.base ?? process.env.PAYGUARD_BASE_URL ?? 'http://localhost:8088';
  const env = devEnv();
  if (command === 'pool') {
    const pool = Array.from({ length: Number(a.count ?? 1000) }, () => {
      const token = `tok_${randomUUID().replace(/-/g, '')}`;
      return { token, metadata: cardMetadata(token, env.VAULT_METADATA_PRIVATE_KEY_PEM) };
    });
    process.stdout.write(JSON.stringify(pool));
    return;
  }
  const key = a.key ?? process.env.PAYGUARD_KEY_ID;
  const secret = a.secret ?? process.env.PAYGUARD_KEY_SECRET;
  if (!key || !secret) throw new Error('--key and --secret (or PAYGUARD_KEY_ID / PAYGUARD_KEY_SECRET) are required');
  if (command === 'balance') {
    console.log(JSON.stringify((await call(base, key, secret, 'GET', '/v1/balance')).body));
    return;
  }
  if (command === 'payments') {
    const count = Number(a.count ?? 10), concurrency = Number(a.concurrency ?? 4), amount = Number(a.amount ?? 2500);
    const statuses = {};
    let next = 0;
    const started = Date.now();
    await Promise.all(Array.from({ length: concurrency }, async () => {
      while (next < count) {
        next++;
        const r = await createPayment(base, key, secret, env.VAULT_METADATA_PRIVATE_KEY_PEM, amount).catch((e) => ({ status: 0, body: { error: String(e) } }));
        const label = r.status === 201 ? `201 ${r.body.status}${r.body.risk?.unscored ? ' (fallback)' : ''}` : `${r.status} ${r.body.code ?? r.body.error ?? ''}`;
        statuses[label] = (statuses[label] ?? 0) + 1;
      }
    }));
    console.log(JSON.stringify({ count, seconds: (Date.now() - started) / 1000, statuses }));
    return;
  }
  throw new Error(`unknown command ${command}`);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  main().catch((e) => { console.error(e.message); process.exit(1); });
}
