# ADR-0027: Dashboard implementation details and the fraud review queue

- **Status:** Accepted. Refines ADR-0020 (dashboard stack) and ADR-0012 (live feed client side).
- **Date:** 2026-12-05

## Context
Phase 6 built `dashboard-web` and the review-queue backend that the dashboard contract (Reviews tag) already promised.

## Decisions

### 1. One API client; no tokens in JavaScript
- All requests go to the gateway origin (`credentials: same-origin`). The session is the HttpOnly `PG_SESSION` cookie.
- State-changing requests echo the `PG_CSRF` cookie in `X-CSRF-Token`.
- Problems become `ApiError` with the contract's stable `code`. A 401 hands over to `/oauth2/authorization/payguard`.
- Requests use absolute same-origin URLs: identical in the browser, and required by Node's fetch in tests.
- **Retries:** TanStack Query retries 5xx and network errors twice and never retries 4xx, because a 403 or 412 is an answer, not a glitch.

### 2. Scope (whose data) lives in one small Zustand store
- Merchant users pick among their memberships; the first one is the default.
- Ops users enter a merchant id, or none for platform-wide figures.
- Every analytics and settings request adds `merchant_id` from this store.
- The gateway and services still enforce tenancy (ADR-0013), so the UI choice is a convenience, never the security boundary.

### 3. Rendering large data
- **Charts:** the client asks for `max_points` equal to the chart width, so the server never returns more points than can be drawn. Series use LTTB sampling (`sampling: 'lttb'`) and `large` mode.
- **Gaps:** nulls stay gaps (`connectNulls: false`), so "no data" is never drawn as zero.
- **ECharts bundle:** the tree-shaken `echarts/core` build registers only the bar and line charts, grid, tooltip, legend, data zoom and the canvas renderer. It is lazy-loaded by chart routes only, which brought it from 1,043 kB to 535 kB (179 kB gzipped).
- **Transactions table:** TanStack Table with a virtualised body (about 20 DOM rows regardless of row count). Cursor pages are fetched when the viewport nears the end.
- **Live feed:**
  - The UI renders 500 ms frames, never individual events, and keeps two minutes of frames for rolling counters.
  - Alerts are prepended as they arrive (at most 50 kept).
  - After an EventSource reconnect, all analytics queries are invalidated (the stream is at-most-once; REST fills the gap, as ADR-0012 specifies).

### 4. Failure isolation and accessibility
- **Error boundaries:** one per route and one per widget, each with a retry. A failing chart leaves the KPIs and the rest of the page working (tested).
- **Accessibility:**
  - Radix primitives for dialogs and tabs.
  - Canvases carry an `aria-label` summary.
  - Live regions announce connection status and alerts.
  - axe-core runs in unit tests (jsdom; colour contrast disabled there) and in Playwright against the real build (colour contrast included).
  - The Playwright run caught one real defect, a slate-400 hint at about 2.6:1 contrast, now fixed.

### 5. Secrets are shown once
API secrets and webhook signing secrets appear in a dialog with a copy button and a "will not be shown again" warning. Closing the dialog drops them from component state; they are never cached by TanStack Query.

### 6. Review queue (payment-service)
- **Endpoints:** `GET /dashboard/v1/reviews` lists the queue oldest first (closest to auto-reject). `POST /dashboard/v1/reviews/{payment_id}/decision` requires a 5-1000 character note.
- **Access:** ops roles with a dashboard session only. Every decision is audit-logged with the note's length, never its text.
- **Approve:** captures at the acquirer for automatic capture; for manual capture the payment moves to `AUTHORIZED`.
- **Reject:** voids the authorisation. The acquirer is called first, outside the transaction, then the state change and its events commit together.
- **One decision only:** a second or concurrent decision gets `409 review_already_decided`.
- **Auto-reject:** reviews still undecided after 24 h (`payguard.payment.review.auto-reject-after`) are voided by the existing recovery job with reason `review_expired`, so funds are never held indefinitely.

### 7. Where the dashboard is served
It is a static build served on the gateway's origin, which the SameSite=Strict cookies require: the CDN or static host routes `/dashboard/v1`, `/oauth2`, `/login` and `/logout` to api-gateway. In development, Vite proxies the same paths. Phase 7 adds the nginx container and docker-compose wiring.

## Testing
| Layer | Tool | What |
| --- | --- | --- |
| Unit / component | Vitest + Testing Library + MSW (contract-typed fixtures) | Formatting by ISO 4217 exponent; CSRF header only on unsafe methods; problem → ApiError; 401 → login; KPIs; widget failure isolation; range and dimension requests; null gaps; SSE frames and alerts with a fake EventSource; virtualisation and cursor paging; If-Match and 412; key creation shows the secret once; revoke confirmation; webhook creation and resend; role-based navigation; review note required |
| End to end | Playwright (Chromium) on the production build, API stubbed per test | Login redirect, real canvas chart, CSRF cookie → header, secret dialog, SSE stream, axe including colour contrast |
| Backend | JUnit + Testcontainers | Review queue: list (contract), approve → capture + event, second decision 409, reject → void, merchants refused, auto-reject after the window |

## Known gaps
| Gap | Phase |
| --- | --- |
| Member management (invite and remove dashboard users); onboarding creates the first admin | 7 |
| Translations beyond English (strings are externalised with react-i18next; Intl handles formats) | Later |
| Full-stack e2e (browser → gateway → services) | 7 (docker-compose) |
| Async exports of raw transactions (ADR-0020) | Later |
