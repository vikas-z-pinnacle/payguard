#!/usr/bin/env bash
# Applies the ClickHouse migrations to a fresh server and verifies:
#   1. retried batches (same insert_deduplication_token) are not double counted,
#      neither in the fact table nor in the materialized-view rollups;
#   2. rollup numbers match the state-machine counting rules;
#   3. ReplacingMergeTree gives one current row per payment;
#   4. row policies isolate merchants and fail closed; merchants can't read platform tables.
# Usage: tools/verify-clickhouse.sh     (needs Docker)
set -euo pipefail
export MSYS_NO_PATHCONV=1

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HOST_ROOT="$ROOT"
if command -v cygpath >/dev/null 2>&1; then HOST_ROOT="$(cygpath -m "$ROOT")"; fi

NAME=payguard-ch-verify
IMAGE=clickhouse/clickhouse-server:25.8
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
cleanup

docker run -d --name "$NAME" \
  -e CLICKHOUSE_USER=admin -e CLICKHOUSE_PASSWORD=admin -e CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT=1 \
  -v "$HOST_ROOT:/repo:ro" "$IMAGE" >/dev/null
for _ in $(seq 1 60); do
  docker exec "$NAME" clickhouse-client -u admin --password admin -q 'SELECT 1' >/dev/null 2>&1 && break
  sleep 1
done

ch()   { docker exec "$NAME" clickhouse-client -u admin --password admin "$@"; }
as()   { local user=$1; shift; docker exec "$NAME" clickhouse-client -u "$user" --password "${user}_pw" "$@"; }

for f in "$ROOT"/analytics/clickhouse/migrations/V*.sql; do
  ch --multiquery --queries-file "/repo/analytics/clickhouse/migrations/$(basename "$f")"
  echo "migrated: $(basename "$f")"
done

# Users as the platform would create them (passwords from the secrets manager in real environments).
ch --multiquery -q "
  CREATE USER ingest IDENTIFIED BY 'ingest_pw' DEFAULT ROLE payguard_ingest;
  GRANT payguard_ingest TO ingest;
  CREATE USER merchant_api IDENTIFIED BY 'merchant_api_pw';
  GRANT payguard_merchant_reader TO merchant_api;
  SET DEFAULT ROLE payguard_merchant_reader TO merchant_api;
  CREATE USER ops_api IDENTIFIED BY 'ops_api_pw';
  GRANT payguard_ops_reader TO ops_api;
  SET DEFAULT ROLE payguard_ops_reader TO ops_api;"

fail=0
check() { # description expected actual
  if [ "$2" == "$3" ]; then echo "PASS: $1 ($3)"; else echo "FAIL: $1: expected [$2], got [$3]"; fail=1; fi
}

# 1. Same batch inserted twice with the same token (ingestor retry after a timeout).
TOKEN="payments.payment.events.v1-7-1000-1007"
for _ in 1 2; do
  as ingest --insert_deduplication_token="$TOKEN" --deduplicate_blocks_in_dependent_materialized_views=1 \
     --queries-file /repo/tools/clickhouse-tests/sample_events.sql
done
check "retried batch deduplicated in fact table" "8" "$(ch -q 'SELECT count() FROM payguard.payment_events')"
check "retried batch deduplicated in rollup (MV)" "4" \
  "$(ch -q 'SELECT sum(attempts) FROM payguard.platform_minute_stats')"

# 2. Rollup numbers for merchant A: 3 attempts, 2 approved, 1 fraud decline; 149.99 captured; 20.00 refunded.
check "merchant A minute rollup" "3	2	1	1	2	14999	2000" "$(ch -q "
  SELECT sum(attempts), sum(approved), sum(declined), sum(fraud_declined),
         sum(captured_count), sum(captured_minor), sum(refunded_minor)
  FROM payguard.merchant_minute_stats WHERE merchant_id = '0193a1b2-0000-7000-8000-0000000000aa'")"
check "approval rate merchant A" "0.6667" "$(ch -q "
  SELECT round(sum(approved) / sum(attempts), 4) FROM payguard.merchant_minute_stats
  WHERE merchant_id = '0193a1b2-0000-7000-8000-0000000000aa'")"
check "platform unscored (fallback) count" "1" "$(ch -q 'SELECT sum(unscored) FROM payguard.platform_minute_stats')"
check "hour rollup breakdown by country (A)" "IN:2,NG:1" "$(ch -q "
  SELECT arrayStringConcat(groupArray(c || ':' || toString(n)), ',') FROM (
    SELECT ip_country AS c, sum(attempts) AS n FROM payguard.merchant_hour_stats
    WHERE merchant_id = '0193a1b2-0000-7000-8000-0000000000aa' GROUP BY c ORDER BY c)")"

# 3. One current row per payment, at the highest version.
check "payments_latest FINAL: one row per payment" "4" "$(ch -q 'SELECT count() FROM payguard.payments_latest FINAL')"
check "payments_latest FINAL: p3 is PARTIALLY_REFUNDED" "PARTIALLY_REFUNDED" "$(ch -q "
  SELECT status FROM payguard.payments_latest FINAL WHERE payment_id = '01938000-0000-7000-8000-00000000a003'")"

# 4. Tenant isolation.
# analytics-api sets the tenant per query (JDBC query settings); here: a SETTINGS clause.
TENANT_B="SETTINGS SQL_payguard_merchant_id = '0193a1b2-0000-7000-8000-0000000000bb'"
check "merchant B sees only its rows" "2" "$(as merchant_api -q "SELECT count() FROM payguard.payment_events $TENANT_B")"
check "merchant B can't see A even when filtering for A" "0" "$(as merchant_api -q \
  "SELECT count() FROM payguard.payment_events WHERE merchant_id = '0193a1b2-0000-7000-8000-0000000000aa' $TENANT_B")"
check "merchant B rollups only include B" "1" "$(as merchant_api -q "SELECT sum(attempts) FROM payguard.merchant_minute_stats $TENANT_B")"
if as merchant_api -q 'SELECT count() FROM payguard.payment_events' >/dev/null 2>&1; then
  echo "FAIL: merchant query without tenant setting succeeded"; fail=1
else
  echo "PASS: merchant query without tenant setting is refused (fail closed)"
fi
if as merchant_api -q "SELECT count() FROM payguard.platform_minute_stats $TENANT_B" >/dev/null 2>&1; then
  echo "FAIL: merchant can read platform-wide stats"; fail=1
else
  echo "PASS: merchant can't read platform-wide tables"
fi
check "ops sees all tenants" "8" "$(as ops_api -q 'SELECT count() FROM payguard.payment_events')"

if [ "$fail" -eq 0 ]; then echo "ClickHouse contracts: ALL PASSED"; else echo "ClickHouse contracts: FAILURES"; exit 1; fi
