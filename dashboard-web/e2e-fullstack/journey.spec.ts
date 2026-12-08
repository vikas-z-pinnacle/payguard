import { type Browser, expect, type Page, test } from '@playwright/test';
import { writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { type Balance, call, createPayment, devEnv } from './payguard-client';

/**
 * The whole platform, as users see it:
 *  ops signs in (Keycloak) → onboards a merchant → the merchant admin signs in → creates an API key in the UI →
 *  a signed API payment is captured → the ledger books it (outbox → Debezium → Kafka → ledger-service) →
 *  the dashboard shows it (Kafka → analytics-ingestor → ClickHouse → analytics-api).
 */
const BASE = process.env.PAYGUARD_BASE_URL ?? 'http://localhost:8088';
const MERCHANT_SUBJECT = '00000000-0000-4000-8000-0000000000b1'; // fixed user id in deploy/compose/keycloak/payguard-realm.json

async function signIn(browser: Browser, username: string, password: string): Promise<Page> {
  const page = await (await browser.newContext()).newPage();
  await page.goto('/');
  await page.waitForURL(/localhost:8180\/realms\/payguard\/protocol\/openid-connect\/auth/);
  await page.fill('#username', username);
  await page.fill('#password', password);
  await page.click('#kc-login');
  await page.waitForURL(`${BASE}/overview`);
  await expect(page.getByRole('navigation', { name: 'Main' })).toBeVisible();
  return page;
}

async function csrf(page: Page): Promise<string> {
  const cookie = (await page.context().cookies()).find((c) => c.name === 'PG_CSRF');
  expect(cookie, 'PG_CSRF cookie').toBeDefined();
  return cookie!.value;
}

/** Polls until fn returns a truthy value (eventual consistency across Kafka hops). */
async function eventually<T>(fn: () => Promise<T | undefined | null | false>, label: string, timeoutMs = 90_000): Promise<T> {
  const deadline = Date.now() + timeoutMs;
  const started = Date.now();
  let last: unknown;
  while (Date.now() < deadline) {
    try {
      const v = await fn();
      if (v) {
        test.info().annotations.push({ type: 'waited', description: `${label}: ${((Date.now() - started) / 1000).toFixed(1)} s` });
        return v;
      }
    } catch (e) {
      last = e;
    }
    await new Promise((r) => setTimeout(r, 2_000));
  }
  throw new Error(`Timed out waiting for ${label}${last ? `: ${String(last)}` : ''}`);
}

test('ops onboards a merchant; the merchant takes a payment that reaches the ledger and the dashboard', async ({ browser }) => {
  // 1. Ops onboards the merchant (PLATFORM_ADMIN, audited).
  const ops = await signIn(browser, 'ops', 'ops');
  const onboard = await ops.request.post('/dashboard/v1/admin/merchants', {
    headers: { 'X-CSRF-Token': await csrf(ops) },
    data: { legal_name: 'Acme Retail Pvt Ltd', display_name: 'Acme', country: 'IN', default_currency: 'INR', mcc: '5411', admin_subject: MERCHANT_SUBJECT },
  });
  expect(onboard.status(), await onboard.text()).toBe(201);
  await ops.context().close();

  // 2. The merchant admin creates an API key in the UI; the secret is shown exactly once.
  const merchant = await signIn(browser, 'merchant', 'merchant');
  await merchant.getByRole('link', { name: 'Developers' }).click();
  await merchant.getByRole('button', { name: 'New API key' }).click();
  const form = merchant.getByRole('dialog');
  await form.getByLabel('payments:write').check();
  await form.getByRole('button', { name: 'Create' }).click();
  const reveal = merchant.getByRole('dialog').filter({ hasText: 'will not be shown again' });
  const keyId = (await reveal.getByRole('heading').textContent())!.trim();
  const secret = await reveal.getByRole('textbox').inputValue();
  expect(keyId).toMatch(/^pk_test_[0-9A-Za-z]{24}$/);
  expect(secret).toMatch(/^sk_/);
  await reveal.getByRole('button', { name: 'Close' }).click();
  await expect(reveal).toBeHidden();
  // Reused by the chaos and load tooling (tools/chaos, tools/load). Local-only, gitignored.
  writeFileSync(fileURLToPath(new URL('../../deploy/compose/.e2e-key.json', import.meta.url)), JSON.stringify({ keyId, secret }));

  // 3. A signed API payment through nginx → gateway (HMAC) → payment-service (fraud, acquirer simulator).
  //    The merchant's state reaches payment-service via the merchant outbox → Debezium → Kafka, so retry until it has.
  const vaultKey = devEnv().VAULT_METADATA_PRIVATE_KEY_PEM!;
  const payment = await eventually(async () => {
    const r = await createPayment(BASE, keyId, secret, vaultKey, 4_200);
    if (r.status !== 201) throw new Error(`${r.status} ${JSON.stringify(r.body)}`);
    return r.body;
  }, 'payment acceptance (merchant state propagated)');
  expect(payment.status).toBe('captured');
  expect(payment.risk.unscored).toBe(false);

  // 4. Ledger: payment outbox → Debezium → Kafka → ledger-service journal → balance.
  const balance = await eventually(async () => {
    const r = await call<Balance>(BASE, keyId, secret, 'GET', '/v1/balance');
    const pending = (r.body.pending ?? []).find((m) => m.currency === 'INR');
    return pending && pending.amount > 0 ? r.body : undefined;
  }, 'ledger balance');
  expect(balance.object).toBe('balance');

  // 5. Analytics: Kafka → analytics-ingestor → ClickHouse → analytics-api → gateway → dashboard.
  await merchant.getByRole('link', { name: 'Overview' }).click();
  await eventually(async () => {
    await merchant.reload();
    const tile = merchant.locator('dt', { hasText: 'Attempts' }).locator('xpath=following-sibling::dd[1]');
    const text = (await tile.textContent({ timeout: 10_000 }))?.replace(/[^0-9]/g, '');
    return text && Number(text) >= 1;
  }, 'dashboard attempts');

  // 6. Signing out ends the session server-side.
  await merchant.request.post('/logout', { headers: { 'X-CSRF-Token': await csrf(merchant) } });
  expect((await merchant.request.get('/dashboard/v1/me')).status()).toBe(401);
});
