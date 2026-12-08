# 02 — Capacity Planning (back-of-the-envelope)

All figures derive from the assumptions in [01-requirements.md](01-requirements.md). Round numbers are deliberate: the goal is the order of magnitude and the decision it drives. Every section ends with **"So what"**: the design consequence.

Handy constants: 1 day = 86,400 s ≈ 10⁵ s. 1 KB = 10³ bytes (decimal, for simplicity).

## 1. Request traffic

| Flow | Average | Peak | Notes |
| --- | --- | --- | --- |
| `POST /v1/payments` | 50M / 86,400 = **579/s** | **5,000/s** | Peak/avg = 8.6 (A1) |
| `GET /v1/payments/{id}` | 579/s | 5,000/s | A2 |
| Captures (manual-capture merchants, 20%) | 116/s | 1,000/s | A7 |
| Refunds (3%) | 17/s | 150/s | A2 |
| Merchant/dashboard API calls | 50/s | 500/s | A9 |
| **Gateway total** | **~1,350/s** | **~11,650/s** | Design for **15,000 rps** (1.3× headroom) |
| Webhook deliveries (outbound) | 868/s | 7,500/s | 1.5 per payment (A4) |

Request bandwidth at peak: 11,650 rps × (1.5 KB request + 2 KB response) ≈ **41 MB/s** through the edge, which is trivial for one load balancer.

**Concurrency (Little's law: in-flight = rate × time in system):**

| Service | Rate | Time per request | In-flight requests |
| --- | --- | --- | --- |
| payment-service (create) | 5,000/s | ~250 ms (mostly waiting on fraud and acquirer) | **~1,250** |
| fraud-service | 5,000/s | ~30 ms | ~150 |
| notification-service (webhooks) | 7,500/s | up to 5 s timeout on slow merchant servers | **up to ~37,500** worst case |

**So what:** payment-service and notification-service mostly *wait* on the network. That is exactly the workload Java 21 **virtual threads** help: thousands of blocked requests cost kilobytes, not a platform thread each. The real limits become DB connections and per-endpoint caps, which we make explicit bulkheads (ADR-0016).

## 2. PostgreSQL (OLTP)

### payment-service

Writes per payment: 2 transactions to create (write-ahead `AUTHORIZING` row, then final status + outbox rows; see architecture §4); +0.2 for manual capture; +0.03 for refunds ≈ **2.25 transactions/payment**. Successful ledger postings are *not* written back to the payment row (only rare rejections are), which saves ~5,000 updates/s at peak.

| Metric | Average | Peak |
| --- | --- | --- |
| Transactions/s | 1,300 | **~11,000** |
| Row writes/s (inserts + updates) | ~4,000 | ~35,000 |
| WAL generated | ~4 MB/s | ~35 MB/s |

Storage per payment: payment row ~1.0 KB including indexes + attempt/status history ~0.3 KB = **1.3 KB → 65 GB/day**.

| Retention | Size |
| --- | --- |
| Hot payments, 180 days (A11) | 65 GB × 180 ≈ **11.7 TB** |
| Outbox (partition dropped after 3 days) | ~2.5 KB × 50M × 3 ≈ 0.4 TB |
| **Total** | **≈ 12 TB** |

**So what:** a single primary (64 vCPU, NVMe-class storage) handles ~11k small transactions/s with roughly 3× headroom, so **we do not shard at launch** (ADR-0004). We do three things to keep that true:
1. Range-partition by month, so archiving old payments means detaching a partition instead of running a huge `DELETE`.
2. Use time-ordered IDs (UUIDv7) for index locality.
3. Carry `merchant_id` in every key, so a later shard-by-merchant is a data move, not a redesign.

**Sharding trigger:** sustained > 60% of measured write capacity, or > 15 TB hot data.

### ledger-service

One payment = one journal entry with ~3 lines (debit acquirer receivable; credit merchant pending; credit fee revenue). Refunds add 3 more lines. ≈ **3.1 lines/payment → 155M lines/day**.

| Metric | Value |
| --- | --- |
| Lines/s at peak | ~15,500 (batched ~250 per transaction → **~60 transactions/s**) |
| Bytes per line incl. indexes | ~230 B |
| Daily growth | 155M × 230 B + 50M journal headers × 150 B ≈ **43 GB/day** |
| Hot retention (90 days) | **~3.9 TB** |
| 7-year legal retention (A11) | ~110 TB → immutable archive (object storage with WORM lock), **not** Postgres |

**So what:**
- Ledger write load is low *if we batch*.
- Storage, not throughput, is the ledger's long-term problem. Balances come from **daily snapshots + entries since the snapshot**, so old partitions can leave Postgres (ADR-0010).
- We never update one balance row per entry: the platform fee account would receive 5,000 updates/s on a single row, a guaranteed hot spot.

### merchant-service, notification-service

Small: 20k merchants, ~100k API keys, webhook delivery log 75M rows/day × 300 B = 22 GB/day, kept 30 days → **0.7 TB**. One modest Postgres instance each.

## 3. Kafka

| Metric | Calculation | Result |
| --- | --- | --- |
| Events/day | 50M payments × 5 events (A4) | 250M |
| Events/s | avg / peak | **2,900 / 25,000** |
| Average event size | Avro payload ~500 B + key + headers (conservative) | 1 KB |
| Producer ingress | 25,000/s × 1 KB | **25 MB/s peak** |
| Broker disk writes | ÷3 compression (zstd) × replication factor 3 | ~25 MB/s cluster-wide |
| Consumer egress | ~3 consumer groups per event | ~75 MB/s peak |
| Storage, 7-day retention | 250 GB/day ÷ 3 (compression) × RF 3 × 7 days | **~1.75 TB**, ~2.6 TB with 50% headroom |

**Partition count** for the main payment events topic:

- Peak messages: 5,000 payments × ~3 events on this topic = 15,000 msg/s.
- Plan for 3× growth: **45,000 msg/s**.
- Slowest consumer group (ledger: Postgres writes, batched) sustains ~1,000 msg/s per partition-consumer.
- 45,000 / 1,000 = 45 → round up to **48**, which divides evenly across 6 brokers and 2, 3, 4, 6, 8, 12, 16 or 24 consumer pods.

Lower-volume topics (merchant config, payouts) get 6–12 partitions. Partition count can grow but never shrink, and growing it re-maps keys, so we size for growth up front.

**So what:** 6 brokers across 3 AZs (2 TB each) are sized for **failure headroom and partition count**, not throughput; Kafka is far from its limits here. Settings: `replication.factor=3`, `min.insync.replicas=2`, `acks=all`, `unclean.leader.election.enable=false`. One AZ can fail without losing acknowledged events or write availability. Details in ADR-0006.

## 4. Redis

Two separate clusters, so a fraud-feature memory blow-up can't take down idempotency and rate limiting (ADR-0008).

### redis-core (idempotency, rate limits, caches, locks, token denylist)

| Use | Calculation | Memory |
| --- | --- | --- |
| Idempotency records (24 h TTL) | (50M creates + 10M captures + 1.5M refunds)/day × ~260 B (key, small hash of status + resource id + request hash, overhead) | **~16 GB** |
| Rate-limit token buckets | 20k merchants × 4 buckets × 150 B | 12 MB |
| API-key metadata + merchant config cache | ~140k entries × ~1 KB | ~140 MB |
| Locks, JWT denylist | bounded by TTL | < 10 MB |
| **Total** | +30% for fragmentation and headroom | **~21 GB** → 3 shards × 7 GB |

We store a **reference** (payment id + status + request hash), not the full response body. A full response (~1 KB) would need ~65 GB. The response is rebuilt from Postgres on a replay, which is rare.

### redis-fraud (velocity features)

| Feature family | Live keys | Bytes/key | Memory |
| --- | --- | --- | --- |
| Per card fingerprint, 24 h (hourly count + amount buckets, distinct IPs) | 35M cards/day | ~600 B | 21 GB |
| Per IP, 10 min (distinct cards: sorted set) | ≤ 3M at peak (5k/s × 600 s) | ~250 B | 0.75 GB |
| Per IP, 24 h counts | 30M | ~150 B | 4.5 GB |
| Per device id, 24 h | 25M | ~300 B | 7.5 GB |
| Per customer email/account, 24 h | 20M | ~200 B | 4 GB |
| **Total** | | +30% | **~50 GB** → 3 shards × ~17 GB |

Throughput: ~4 round trips per scoring (pipelined Lua scripts grouped by hash slot) × 5,000/s = **20k script calls/s, ~100k key operations/s**. That is comfortable for 3 primaries.

## 5. ClickHouse

| Table | Rows/day | Compressed bytes/row | Per day |
| --- | --- | --- | --- |
| `payment_events` (every lifecycle change) | 200M | ~80 B | 16 GB |
| `payments_latest` (ReplacingMergeTree, 1 row per payment after merges) | 50M | ~100 B | 5 GB |
| `fraud_decisions` | 50M | ~60 B | 3 GB |
| `webhook_deliveries` | 75M | ~40 B | 3 GB |
| Pre-aggregated rollups (minute × merchant × dimensions) | — | — | < 1 GB |
| **Total per replica** | **375M rows** | | **~27 GB/day** |

- Raw retention 13 months: 27 GB × 395 ≈ **10.7 TB per replica, 21 TB** for 2 replicas.
- Aggregates are kept 5 years (small).
- Hot/cold tiering: the last 30 days on NVMe, older data on object-storage-backed disks.

**Ingestion:**
- Rate: 375M rows/day = 4.3k rows/s average, **~37k rows/s at peak**.
- Batching: flush at 100k rows or 1 s, which gives ≈ 1 insert/s per table per shard. That is ClickHouse's comfort zone; many small inserts create too many parts.

**Query target (N5: 1B+ rows in < 2 s):**
- Largest merchant (20%), 30 days: 40M × 30 = **1.2B rows**.
- Rows are sorted by `(merchant_id, created_at)`, so ClickHouse reads only that merchant's granules and only the 2–4 columns the query uses.
- At ~1B rows/s per node, spread over 3 shards: **~0.4–0.8 s**.
- Platform-wide (ops) dashboards read the minute-level rollups, roughly 1,000× fewer rows.

**So what:** a 3-shard × 2-replica cluster (32 vCPU, 8 TB each) meets N5 with headroom. The ORDER BY key is the single most important analytics decision (Phase 2 schema).

## 6. Compute (initial sizing; autoscaling adjusts)

| Service | Sizing logic | Start |
| --- | --- | --- |
| api-gateway | ~2,500 rps per 2-vCPU pod (HMAC + Redis call) → 15k rps | 6–8 pods |
| payment-service | 1,250 in-flight (virtual threads); DB time ~10 ms × 5k/s = 50 busy connections | 8 pods × pool 20 |
| fraud-service | ~5 ms CPU per score × 5k/s = 25 vCPU | 10 pods × 4 vCPU |
| ledger-service | 48 partitions → up to 48 consumers; batched | 6 pods |
| notification-service | up to 37k in-flight HTTP calls (virtual threads); per-endpoint caps | 6 pods |
| analytics-ingestor | 37k rows/s peak | 3 pods |
| analytics-api | 200 queries/s peak, mostly waiting on ClickHouse; 2,000 SSE connections | 4 pods |
| merchant-service | low traffic; cached by gateway | 2 pods |

## 7. Cost drivers and levers

No dollar figures here: they depend on region, commitment discounts and managed-vs-self-hosted choices. Phase 7 prices this with the provider's calculator. These are the drivers, roughly in order of expected spend:

1. **ClickHouse storage + compute** (21 TB, 6 nodes). Lever: tiered storage to object storage after 30 days; shorter raw retention with longer rollup retention.
2. **PostgreSQL** (payment + ledger primaries with synchronous standbys, ~16 TB provisioned high-IOPS storage). Lever: aggressive archiving (180/90-day hot windows); right-size IOPS.
3. **Compute for always-on peak headroom**. Lever: autoscaling on concurrency (not CPU) for I/O-bound services; scale to a floor at night.
4. **Cross-AZ data transfer** (Kafka replication, Postgres sync standby, ClickHouse replication). Lever: rack-aware Kafka consumers (fetch from the same-AZ replica); zstd compression.
5. **Observability** (logs at 10k+ rps). Lever: sample successful-request logs, keep 100% of errors; traces tail-sampled.
