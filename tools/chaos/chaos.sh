#!/usr/bin/env bash
# Chaos scenarios against the docker-compose stack (tools/stack.sh up, then the full-stack e2e, which saves
# an API key to deploy/compose/.e2e-key.json). Each scenario breaks one dependency and checks the designed
# behaviour from the ADRs, then restores it.
#   tools/chaos/chaos.sh all | redis | fraud | connect | clickhouse | crash | registry
set -uo pipefail
export MSYS_NO_PATHCONV=1
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
# Git Bash on Windows: docker and node are Windows programs and need C:/... paths (MSYS conversion is off above).
if command -v cygpath >/dev/null 2>&1; then ROOT="$(cygpath -m "$ROOT")"; fi
DC=(docker compose -f "$ROOT/deploy/compose/docker-compose.yml")
KEYFILE="$ROOT/deploy/compose/.e2e-key.json"
[ -f "$KEYFILE" ] || { echo "Run the full-stack e2e first (it creates $KEYFILE)"; exit 2; }
export PAYGUARD_KEY_ID="$(node -e "console.log(require(process.argv[1]).keyId)" "$KEYFILE")"
export PAYGUARD_KEY_SECRET="$(node -e "console.log(require(process.argv[1]).secret)" "$KEYFILE")"
export PAYGUARD_BASE_URL="${PAYGUARD_BASE_URL:-http://localhost:8088}"
LOADGEN=(node "$ROOT/tools/loadgen/payguard.mjs")
failures=0

pass() { echo "PASS  $*"; }
fail() { echo "FAIL  $*"; failures=$((failures + 1)); }
# Payments captured, fraud-scored or decided by the fallback policy (what an availability scenario checks).
captured() { node -e "const s=JSON.parse(process.argv[1]).statuses;console.log(Object.entries(s).filter(([k])=>k.startsWith('201 captured')).reduce((a,[,n])=>a+n,0))" "$1"; }
payments() { "${LOADGEN[@]}" payments --count "$1" --concurrency "${2:-4}" --amount "${3:-2500}"; }
pending_inr() { "${LOADGEN[@]}" balance | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{const b=JSON.parse(s);console.log((b.pending||[]).filter(m=>m.currency==='INR').reduce((a,m)=>a+m.amount,0))})"; }
psql_payments() { "${DC[@]}" exec -T postgres psql -U postgres -d payments -tAc "$1"; }
ch_count() { "${DC[@]}" exec -T clickhouse clickhouse client -u admin --password admin -q "SELECT count() FROM payguard.payment_events"; }
wait_healthy() { for _ in $(seq 1 60); do [ "$("${DC[@]}" ps --format '{{.Health}}' "$1")" = healthy ] && return 0; sleep 3; done; return 1; }
until_ok() { local deadline=$(( $(date +%s) + $1 )); shift; while [ "$(date +%s)" -lt "$deadline" ]; do eval "$*" && return 0; sleep 3; done; return 1; }

# 1. redis-core down: idempotency falls back to Postgres; rate limiting to the per-pod bucket; nonces skipped.
scenario_redis() {
  "${DC[@]}" stop redis-core >/dev/null 2>&1
  out="$(payments 10)"; echo "      $out"
  "${DC[@]}" start redis-core >/dev/null 2>&1; wait_healthy redis-core
  [ "$(captured "$out")" = 10 ] && pass "redis-core down: 10/10 payments captured (DB idempotency, per-pod rate limit)" \
    || fail "redis-core down: expected 10 captured"
}

# 2. fraud-service down: the merchant's fallback policy decides (THRESHOLD: approve <= 200.00), marked unscored.
scenario_fraud() {
  "${DC[@]}" stop fraud-service >/dev/null 2>&1
  out="$(payments 5 2 2500)"; echo "      $out"
  big="$(payments 2 1 900000)"; echo "      $big"
  "${DC[@]}" start fraud-service >/dev/null 2>&1; wait_healthy fraud-service
  [[ "$out" == *'"201 captured (fallback)":5'* ]] && pass "fraud-service down: small payments approved by fallback, flagged unscored" \
    || fail "fraud-service down: expected 5 fallback approvals"
  [[ "$big" == *'201 declined'* ]] && pass "fraud-service down: payments above the fallback threshold are declined" \
    || fail "fraud-service down: expected large payments declined"
}

# 3. Kafka Connect (Debezium) down: payments still succeed (outbox in the same transaction); the ledger
#    catches up when CDC resumes - nothing lost.
scenario_connect() {
  before="$(pending_inr)"
  "${DC[@]}" stop connect >/dev/null 2>&1
  out="$(payments 5 2 1000)"; echo "      $out"
  sleep 5; during="$(pending_inr)"
  "${DC[@]}" start connect >/dev/null 2>&1; wait_healthy connect
  if [ "$(captured "$out")" = 5 ] && [ "$during" = "$before" ] \
     && until_ok 120 '[ "$(pending_inr)" -gt "$before" ]'; then
    pass "connect down: payments accepted, ledger unchanged while CDC was down ($before), caught up after restart ($(pending_inr))"
  else
    fail "connect down: before=$before during=$during after=$(pending_inr) out=$out"
  fi
}

# 4. ClickHouse paused: ingestion pauses (back-pressure), resumes after; no loss, no duplicates (ADR-0025).
scenario_clickhouse() {
  before="$(ch_count)"
  "${DC[@]}" pause clickhouse >/dev/null 2>&1
  out="$(payments 5 2 1500)"; echo "      $out"
  sleep 10
  "${DC[@]}" unpause clickhouse >/dev/null 2>&1
  # 5 payments = 10 events (authorized + captured), plus nothing else running.
  if until_ok 120 '[ "$(ch_count)" -ge $((before + 10)) ]'; then
    sleep 10; after="$(ch_count)"
    [ "$after" -eq $((before + 10)) ] && pass "clickhouse paused: all 10 events arrived after resume, no duplicates" \
      || fail "clickhouse paused: expected exactly $((before + 10)) rows, got $after"
  else
    fail "clickhouse paused: events did not arrive (before=$before now=$(ch_count))"
  fi
}

# 5. payment-service killed mid-traffic: no payment is left stuck in AUTHORIZING (recovery job, ADR-0003).
scenario_crash() {
  payments 40 8 >/dev/null 2>&1 &
  load=$!
  sleep 2
  "${DC[@]}" kill -s SIGKILL payment-service >/dev/null 2>&1
  wait "$load" 2>/dev/null
  "${DC[@]}" start payment-service >/dev/null 2>&1; wait_healthy payment-service
  if until_ok 120 '[ "$(psql_payments "SELECT count(*) FROM payments WHERE status = '"'"'AUTHORIZING'"'"'")" = 0 ]'; then
    pass "payment-service SIGKILL mid-traffic: no payment left in AUTHORIZING after recovery"
  else
    fail "payment-service crash: $(psql_payments "SELECT count(*) FROM payments WHERE status = 'AUTHORIZING'") stuck in AUTHORIZING"
  fi
}

# 6. Schema registry down while payment-service (re)starts: running pods keep working (cached schema ids); a new
#    pod must report NOT ready (it could not write events) and become ready by itself when the registry returns.
#    Before ADR-0029 the new pod reported ready and failed every payment.
readiness_code() { "${DC[@]}" exec -T payment-service sh -c 'wget -qS -O /dev/null 127.0.0.1:8080/actuator/health/readiness 2>&1 | head -1' | grep -oE '[0-9]{3}' | head -1; }
scenario_registry() {
  "${DC[@]}" stop schema-registry >/dev/null 2>&1
  out="$(payments 5 1)"; echo "      running pod: $out"
  "${DC[@]}" up -d --force-recreate --no-deps payment-service >/dev/null 2>&1
  until_ok 120 '[ "$(readiness_code)" = 503 ]'; during="$(readiness_code)"
  "${DC[@]}" start schema-registry >/dev/null 2>&1
  wait_healthy payment-service; after="$(payments 5 1)"; echo "      after recovery: $after"
  if [ "$(captured "$out")" = 5 ] && [ "$during" = 503 ] && [ "$(captured "$after")" = 5 ]; then
    pass "schema registry down: running pod kept writing; restarted pod stayed not ready (503), then ready without restart"
  else
    fail "schema registry down: running=$out readiness_during=$during after=$after"
  fi
}

case "${1:-all}" in
  all) scenario_redis; scenario_fraud; scenario_connect; scenario_clickhouse; scenario_crash; scenario_registry ;;
  redis|fraud|connect|clickhouse|crash|registry) "scenario_$1" ;;
  *) echo "usage: $0 all|redis|fraud|connect|clickhouse|crash|registry"; exit 2 ;;
esac
echo "chaos: $failures failure(s)"
exit "$failures"
