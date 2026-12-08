# dashboard-web

The PayGuard merchant and ops dashboard: React 18, TypeScript (strict), Vite, TanStack Query/Table/Virtual, ECharts, Radix UI + Tailwind, react-i18next. Decisions: [ADR-0020](../docs/adr/0020-dashboard-frontend-stack.md), [ADR-0027](../docs/adr/0027-dashboard-implementation.md).

It talks only to the api-gateway BFF on the same origin. The session is an HttpOnly cookie; no tokens are ever in JavaScript.

```bash
npm ci
npm run dev        # http://localhost:5173, proxies /dashboard/v1, /oauth2, /login, /logout to PAYGUARD_GATEWAY_URL (default http://localhost:8080)
npm run verify     # typecheck + lint + unit tests + production build
npx playwright install chromium && npm run e2e   # browser tests against the production build
```

| Path | What |
| --- | --- |
| `src/shared/api` | Fetch client (CSRF header, problem+json, 401 → login) and contract types |
| `src/shared/format` | Money by ISO 4217 exponent, dates, time ranges |
| `src/shared/session` | `/me`, roles, merchant scope (Zustand) |
| `src/shared/ui`, `src/shared/charts` | Radix/Tailwind UI kit, error boundaries, lazily loaded tree-shaken ECharts |
| `src/features/*` | overview, live-feed (SSE), transactions (virtualised), settings (If-Match), developers (API keys, webhooks), reviews (ops) |
| `src/test` | MSW server with contract-typed fixtures, render helpers, axe checks |
| `e2e` | Playwright specs |
