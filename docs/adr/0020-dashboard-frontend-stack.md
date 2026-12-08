# ADR-0020: Dashboard: React 18 + TypeScript, Vite, TanStack Query/Table/Virtual, Apache ECharts

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
The dashboard (F8) shows a live feed (ADR-0012), large transaction tables, and charts over long time ranges (100k+ points), for merchant and ops users. React 18 and TypeScript are mandated. It must be accessible, internationalisable and resilient to partial backend failures.

## Decisions

| Concern | Choice | Alternatives and why not |
| --- | --- | --- |
| Build | **Vite**, TypeScript `strict` + `noUncheckedIndexedAccess` | CRA is deprecated; Next.js adds SSR we don't need (authenticated app behind a BFF) |
| Routing | **React Router** (data routers, lazy routes for code splitting) | TanStack Router is more type-safe but less familiar; either works |
| Server state | **TanStack Query** (cache, retries, background refetch, SSE frames merged into the cache) | Redux Toolkit Query: heavier for a read-mostly app |
| Client state | Local component state; **Zustand** only for cross-page UI state (filters, layout) | Redux: unnecessary |
| Tables | **TanStack Table + TanStack Virtual**; server-side cursor pagination and sorting | AG Grid: powerful but heavy and commercial for advanced features |
| Charts | **Apache ECharts** (canvas renderer, `large` and `progressive` modes, built-in LTTB sampling, geo maps) | Recharts (SVG) struggles beyond ~10k points; uPlot is fastest for time series but lacks maps and pies |
| UI primitives | **Radix UI** (accessible, unstyled) + **Tailwind CSS** | Heavy component suites make accessibility and theming harder to control |
| i18n | **react-i18next** + `Intl.NumberFormat`/`DateTimeFormat` for currency and dates (minor units formatted per ISO 4217 exponent) | — |
| Testing | Vitest + Testing Library, **MSW** for API mocks, Playwright e2e, axe-core accessibility checks in CI | — |
| Auth | BFF session cookie (ADR-0013); no tokens in JS | — |

**Handling 100k+ points:**
1. The **server never returns more points than the chart can show**: analytics-api buckets time series to ≤ ~2,000 points per series from the requested pixel width (ClickHouse `toStartOfInterval` with an interval chosen from range ÷ width).
2. ECharts applies LTTB sampling and progressive rendering for anything larger (e.g. scatter plots for fraud analysis).
3. Raw-row exports go through an async export job, not the browser.

**Structure:** feature-based folders (`features/live-feed`, `features/transactions`, `features/fraud-alerts`, `features/revenue`, `features/settings`), each with its API hooks, components and tests. Plus `shared/` for UI kit, API client and formatting. An **error boundary per route and per dashboard widget**, so a failing chart doesn't blank the page.

## Consequences
- Positive: proven libraries, small bundles per route, charts responsive at large data sizes.
- **Gave up:** server-side rendering (not needed behind authentication).
