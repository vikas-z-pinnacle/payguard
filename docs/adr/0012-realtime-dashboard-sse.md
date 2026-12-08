# ADR-0012: Server-Sent Events for the live dashboard feed

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
The dashboard shows a live transaction feed and fraud alerts (F8) to up to 2,000 concurrent viewers (A9). Data flows **server → browser only**; user actions (filters, settings) are ordinary REST calls. The largest merchant produces up to 1,000 payments/s, which no human can read row by row.

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| Polling every few seconds | Simplest; cacheable | Latency = interval; 2,000 users × every 2 s = 1,000 extra queries/s against ClickHouse |
| WebSocket | Bi-directional, binary | We don't need client → server messages; needs its own auth handshake, sticky routing and custom reconnect/resume; more gateway and LB configuration |
| **SSE (`text/event-stream`)** | Plain HTTP (works through the gateway, ALB and HTTP/2, same cookie auth as REST); built-in reconnect with `Last-Event-ID`; trivial to test with curl | One-way only (fine); browsers limit 6 connections per origin on HTTP/1.1 (we serve over HTTP/2 and use one stream per tab) |

## Decision
**SSE**, served by analytics-api through the gateway.

- **Fan-out:** each analytics-api pod runs a *broadcast* consumer on `payments.payment.events.v1` and `fraud.decision.events.v1`:
  - a unique consumer group per pod, starting at `latest`, with no offset commits;
  - events are filtered to the tenants connected to that pod.
  - Each pod reads the full topic (~25 MB/s at peak), well within one pod's budget; no extra pub/sub system needed.
- **Volume control per connection:** events are coalesced into a frame every **500 ms**: up to 50 sampled transactions + exact counters (count, amount, approval rate) for the window. **Fraud alerts are never sampled.** The UI renders from frames, not individual events.
- **Resume:** the frame id is the event time. On reconnect the client refetches the last 5 minutes via REST (TanStack Query) and then resumes the stream. Gaps are filled by queries, so the stream can stay at-most-once.
- **Limits:** max 3 streams per user, heartbeat comment every 15 s (keeps idle proxies from closing the connection), server-side timeout at 30 min (client reconnects transparently).

## Consequences
- Positive: one protocol stack (HTTP) end to end; no sticky sessions; scales by adding pods.
- Negative: each analytics-api pod consumes the full event stream; past ~20 pods we'd move fan-out to Redis pub/sub per merchant.
- **Gave up:** a bi-directional channel. If collaborative features (e.g. analysts claiming review cases live) appear, revisit WebSocket for that feature only.
