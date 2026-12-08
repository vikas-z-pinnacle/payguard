import { expect, type Page, test } from '@playwright/test';
import axe from 'axe-core';
import * as f from '../src/test/fixtures';

/** Stubs the BFF with contract-shaped fixtures; tests override routes they care about. */
async function stubApi(page: Page) {
  const json = (body: unknown, status = 200) => ({ status, contentType: 'application/json', body: JSON.stringify(body) });
  await page.route('**/dashboard/v1/me', (r) => r.fulfill(json(f.merchantAdmin)));
  await page.route('**/dashboard/v1/analytics/summary**', (r) => r.fulfill(json(f.summary)));
  await page.route('**/dashboard/v1/analytics/timeseries**', (r) => r.fulfill(json(f.timeseries)));
  await page.route('**/dashboard/v1/analytics/breakdown**', (r) => r.fulfill(json(f.breakdown)));
  await page.route('**/dashboard/v1/analytics/fraud-alerts**', (r) => r.fulfill(json(f.alerts)));
  await page.route('**/dashboard/v1/merchant/api-keys**', (r) => r.fulfill(json(f.apiKeys)));
  await page.route('**/dashboard/v1/merchant/webhook-endpoints**', (r) => r.fulfill(json(f.endpoints)));
}

/** axe-core in the real browser, colour contrast included. */
async function expectAccessible(page: Page) {
  await page.addScriptTag({ content: axe.source });
  const violations = await page.evaluate(async () => {
    const result = await (window as unknown as { axe: typeof axe }).axe.run(document);
    return result.violations.map((v) => `${v.id}: ${v.help} (${v.nodes.map((n) => n.target.join(" ")).join(", ")})`);
  });
  expect(violations).toEqual([]);
}

test('signed-out users are sent to the OIDC login', async ({ page }) => {
  await page.route('**/dashboard/v1/me', (r) =>
    r.fulfill({ status: 401, contentType: 'application/problem+json', body: JSON.stringify({ type: 'about:blank', title: 'Unauthorized', status: 401, code: 'unauthorized' }) }));
  await page.route('**/oauth2/authorization/payguard', (r) => r.fulfill({ status: 200, contentType: 'text/html', body: '<h1>IdP login</h1>' }));
  await page.goto('/overview');
  await expect(page).toHaveURL(/\/oauth2\/authorization\/payguard$/);
});

test('overview renders figures and a real canvas chart, accessibly', async ({ page }) => {
  await stubApi(page);
  await page.goto('/');
  await expect(page).toHaveURL(/\/overview$/);
  await expect(page.getByText('1,250')).toBeVisible();
  await expect(page.getByRole('img', { name: /3 hour buckets/ }).locator('canvas')).toBeVisible();
  await expect(page.getByText('pay_0193a1b200007000800000000000a003')).toBeVisible();
  await expectAccessible(page);
});

test('creating an API key sends the CSRF token and shows the secret once', async ({ page, context }) => {
  await stubApi(page);
  await context.addCookies([{ name: 'PG_CSRF', value: 'csrf-e2e', url: 'http://localhost:4173' }]);
  let csrf: string | undefined;
  await page.route(/\/dashboard\/v1\/merchant\/api-keys(\?.*)?$/, async (r) => {
    if (r.request().method() !== 'POST') return r.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(f.apiKeys) });
    csrf = r.request().headers()['x-csrf-token'];
    return r.fulfill({ status: 201, contentType: 'application/json',
      body: JSON.stringify({ ...f.apiKeys[0], key_id: 'pk_test_E2eE2eE2eE2eE2eE2eE2eE2e', secret: 'sk_e2e_secret' }) });
  });
  await page.goto('/developers');
  await page.getByRole('button', { name: 'New API key' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Create' }).click();
  await expect(page.getByRole('dialog', { name: 'pk_test_E2eE2eE2eE2eE2eE2eE2eE2e' }).getByRole('textbox')).toHaveValue('sk_e2e_secret');
  expect(csrf).toBe('csrf-e2e');
  await expectAccessible(page);
});

test('the live feed renders frames streamed over SSE', async ({ page }) => {
  await stubApi(page);
  const events = [f.frame(12, new Date().toISOString())].map((fr) => `event: frame\ndata: ${JSON.stringify(fr)}\n\n`).join('')
    + `event: fraud_alert\ndata: ${JSON.stringify(f.alerts[0])}\n\n`;
  await page.route('**/dashboard/v1/analytics/live**', (r) =>
    r.fulfill({ status: 200, headers: { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' }, body: events }));
  await page.goto('/live');
  await expect(page.getByText('Recent transactions')).toBeVisible();
  await expect(page.getByRole('region', { name: 'Last 60 seconds' }).getByText('12', { exact: true })).toBeVisible();
  await expect(page.getByText('pay_0193a1b200007000800000000000a003')).toBeVisible();
});
