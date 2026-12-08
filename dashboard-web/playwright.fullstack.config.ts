import { defineConfig, devices } from '@playwright/test';

/**
 * Full-stack e2e: a real browser against the docker-compose stack (tools/stack.sh up):
 * nginx → api-gateway → Keycloak (OIDC) → every service, Debezium, Kafka, ClickHouse.
 *   npx playwright test -c playwright.fullstack.config.ts
 */
export default defineConfig({
  testDir: './e2e-fullstack',
  timeout: 240_000,
  expect: { timeout: 15_000 },
  workers: 1,
  reporter: process.env.CI ? [['github'], ['html', { open: 'never' }]] : 'list',
  use: {
    baseURL: process.env.PAYGUARD_BASE_URL ?? 'http://localhost:8088',
    trace: 'retain-on-failure',
    actionTimeout: 20_000,      // a missing element fails fast instead of at the test timeout
    navigationTimeout: 30_000,
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
});
