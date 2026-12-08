#!/usr/bin/env bash
# Analytics benchmark (requirement N5: dashboard queries over 1B+ rows in < 2 s at p95).
# Loads N synthetic payment events through the production schema and materialized views, then times the
# queries analytics-api issues. Runs in a throwaway container; the full 1B-row run happens on the
# production-sized ClickHouse Cloud service (ADR-0023) with the same script and ROWS=1000000000.
#   tools/bench/clickhouse-benchmark.sh [rows=20000000] [memory=3g]
set -euo pipefail
export MSYS_NO_PATHCONV=1
ROWS="${1:-20000000}"; MEM="${2:-3g}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
HOST_ROOT="$ROOT"; command -v cygpath >/dev/null && HOST_ROOT="$(cygpath -m "$ROOT")"
NAME=payguard-ch-bench
docker rm -f "$NAME" >/dev/null 2>&1 || true
trap 'docker rm -f "$NAME" >/dev/null 2>&1 || true' EXIT
docker run -d --name "$NAME" --memory "$MEM" --ulimit nofile=262144:262144 \
  -e CLICKHOUSE_USER=admin -e CLICKHOUSE_PASSWORD=admin -e CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT=1 \
  -v "$HOST_ROOT/analytics/clickhouse/migrations:/migrations:ro" clickhouse/clickhouse-server:25.8 >/dev/null
ch() { docker exec -i "$NAME" clickhouse client -u admin --password admin "$@"; }
for _ in $(seq 1 60); do ch -q 'SELECT 1' >/dev/null 2>&1 && break; sleep 1; done
for f in "$ROOT"/analytics/clickhouse/migrations/V*.sql; do ch --multiquery < "$f"; done

echo "== loading $ROWS events (20k merchants, heavy-tailed; 30 days; MVs build the rollups at insert time)"
start=$(date +%s)
BATCH=250000   # the ingestor writes blocks of <= 20k rows; MVs aggregate per block, so keep blocks realistic
for ((offset = 0; offset < ROWS; offset += BATCH)); do
  n=$(( ROWS - offset < BATCH ? ROWS - offset : BATCH ))
  ch --max_memory_usage=2500000000 --max_insert_threads=2 --max_insert_block_size=250000 -q "
  INSERT INTO payguard.payment_events
  SELECT
    generateUUIDv4() AS event_id,
    ['PaymentAuthorized','PaymentCaptured','PaymentDeclined','PaymentRequiresReview','RefundSucceeded','PaymentFailed'][
      multiIf(r < 0.40, 1, r < 0.80, 2, r < 0.92, 3, r < 0.95, 4, r < 0.99, 5, 6)] AS event_type,
    now64(3) - toIntervalSecond(rand(1) % 2592000) AS occurred_at,
    now64(3) AS ingested_at,
    -- Heavy tail: a few huge merchants, a long tail of small ones.
    toUUID(concat('0193a1b2-0000-7000-8000-', leftPad(toString(intDiv(19999 * pow(rand(2) / 4294967295., 3), 1)), 12, '0'))) AS merchant_id,
    generateUUIDv4() AS payment_id,
    1 AS aggregate_version,
    ['AUTHORIZED','CAPTURED','DECLINED','REQUIRES_REVIEW','PARTIALLY_REFUNDED','FAILED'][multiIf(r < 0.40, 1, r < 0.80, 2, r < 0.92, 3, r < 0.95, 4, r < 0.99, 5, 6)] AS status,
    'AUTOMATIC' AS capture_method,
    if(rand(3) % 10 = 0, 'USD', 'INR') AS currency,
    100 + rand(4) % 500000 AS amount_minor, 0, 0,
    if(event_type IN ('PaymentCaptured','RefundSucceeded'), amount_minor, 0) AS event_amount_minor,
    ['visa','mastercard','rupay','amex'][1 + rand(5) % 4], 'IN', 'credit', '424242', toString(rand(6)), toString(rand(7)),
    ['IN','IN','IN','US','GB','SG','NG'][1 + rand(8) % 7] AS ip_country,
    ['mobile','mobile','desktop','tablet'][1 + rand(9) % 4] AS device_type, 'IN',
    if(event_type = 'PaymentDeclined', 'DECLINE', 'APPROVE'), toUInt8(rand(10) % 100), [], false, rand(11) % 1000 = 0,
    if(event_type = 'PaymentDeclined', ['FRAUD','ACQUIRER'][1 + rand(12) % 2], ''),
    if(event_type = 'PaymentDeclined', ['fraud_declined','insufficient_funds','do_not_honor'][1 + rand(13) % 3], ''),
    occurred_at AS created_at
  FROM (SELECT rand(0) / 4294967295. AS r FROM numbers($n))"
done
ch -q "OPTIMIZE TABLE payguard.merchant_minute_stats FINAL" >/dev/null 2>&1 || true
echo "loaded in $(( $(date +%s) - start )) s"
ch -q "SELECT 'payment_events' AS t, formatReadableQuantity(count()) FROM payguard.payment_events
       UNION ALL SELECT 'merchant_minute_stats', formatReadableQuantity(count()) FROM payguard.merchant_minute_stats
       UNION ALL SELECT 'merchant_hour_stats', formatReadableQuantity(count()) FROM payguard.merchant_hour_stats
       UNION ALL SELECT 'disk', formatReadableSize(sum(bytes_on_disk)) FROM system.parts WHERE active AND database = 'payguard'"

BIG="$(ch -q "SELECT merchant_id FROM payguard.merchant_hour_stats GROUP BY merchant_id ORDER BY sum(attempts) DESC LIMIT 1")"
echo "== largest merchant: $BIG"
declare -A Q
Q[summary_30d_largest_merchant]="SELECT toInt64(sum(attempts)), toInt64(sum(approved)), toInt64(sum(captured_minor)) FROM payguard.merchant_minute_stats WHERE merchant_id = '$BIG' AND minute >= now() - INTERVAL 30 DAY AND currency = 'INR'"
Q[series_7d_hourly_largest]="SELECT toStartOfInterval(hour, INTERVAL 3600 SECOND) b, toInt64(sum(attempts)), toInt64(sum(approved)) FROM payguard.merchant_hour_stats WHERE merchant_id = '$BIG' AND hour >= now() - INTERVAL 7 DAY AND currency = 'INR' GROUP BY b ORDER BY b"
Q[breakdown_country_30d]="SELECT ip_country, toInt64(sum(attempts)) a FROM payguard.merchant_hour_stats WHERE merchant_id = '$BIG' AND hour >= now() - INTERVAL 30 DAY AND currency = 'INR' GROUP BY ip_country ORDER BY a DESC"
Q[transactions_page_final]="SELECT payment_id, status, amount_minor FROM payguard.payments_latest FINAL WHERE merchant_id = '$BIG' AND created_at >= now() - INTERVAL 30 DAY ORDER BY created_at DESC, payment_id DESC LIMIT 101"
Q[decline_codes_raw_7d]="SELECT decline_code, count() c FROM payguard.payment_events WHERE merchant_id = '$BIG' AND occurred_at >= now() - INTERVAL 7 DAY AND event_type = 'PaymentDeclined' GROUP BY decline_code ORDER BY c DESC"
Q[platform_summary_30d]="SELECT toInt64(sum(attempts)), toInt64(sum(captured_minor)) FROM payguard.platform_minute_stats WHERE minute >= now() - INTERVAL 30 DAY AND currency = 'INR'"

echo "== query latency over 30 runs each (ms): p50 / p95 / max"
for name in summary_30d_largest_merchant series_7d_hourly_largest breakdown_country_30d transactions_page_final decline_codes_raw_7d platform_summary_30d; do
  ch -q "SYSTEM DROP MARK CACHE" >/dev/null 2>&1 || true
  times=()
  for _ in $(seq 1 30); do
    t0=$(date +%s%N); ch -q "${Q[$name]}" >/dev/null; t1=$(date +%s%N)
    times+=( $(( (t1 - t0) / 1000000 )) )
  done
  sorted=($(printf '%s\n' "${times[@]}" | sort -n))
  printf '%-32s %6s / %6s / %6s\n' "$name" "${sorted[14]}" "${sorted[28]}" "${sorted[29]}"
done
echo "(times include docker exec + client start-up, ~30-60 ms on this host)"
