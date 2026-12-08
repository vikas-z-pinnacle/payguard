#!/usr/bin/env bash
# Loads the Redis Lua contracts into a fresh Redis and verifies their behaviour.
# Usage: tools/verify-redis.sh     (needs Docker)
set -euo pipefail
export MSYS_NO_PATHCONV=1

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HOST_ROOT="$ROOT"
if command -v cygpath >/dev/null 2>&1; then HOST_ROOT="$(cygpath -m "$ROOT")"; fi

NAME=payguard-redis-verify
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
cleanup
docker run -d --name "$NAME" -v "$HOST_ROOT:/repo:ro" redis:7.4-alpine >/dev/null
for _ in $(seq 1 30); do docker exec "$NAME" redis-cli ping >/dev/null 2>&1 && break; sleep 1; done

LUA=/repo/contracts/redis/lua
# Usage: run <script> <keys...> , <args...>   -> prints the reply items space-separated
run() { local script=$1; shift; docker exec "$NAME" redis-cli --no-raw --eval "$LUA/$script" "$@" | sed -E 's/^[0-9]+\) //; s/^\(integer\) //; s/"//g' | tr '\n' ' ' | sed 's/ $//'; }

fail=0
check() { if [ "$2" == "$3" ]; then echo "PASS: $1 ($3)"; else echo "FAIL: $1: expected [$2], got [$3]"; fail=1; fi; }

# --- Token bucket: capacity 5, refill 0.01/s (one token per 100 s, so the ~200 ms each
#     docker exec takes can't refill a token mid-test). Five requests pass, the sixth is limited.
results=""
for _ in 1 2 3 4 5 6; do
  results+="$(run token_bucket.lua 'rl:{key_test}:payments' , 5 0.01 1 | cut -d' ' -f1)"
done
check "token bucket allows burst of 5 then limits" "111110" "$results"
retry_ms="$(run token_bucket.lua 'rl:{key_test}:payments' , 5 0.01 1 | cut -d' ' -f3)"
if [ "$retry_ms" -gt 90000 ] && [ "$retry_ms" -le 100000 ]; then echo "PASS: limited request gets Retry-After ${retry_ms} ms (~1 token / 100 s)"; else echo "FAIL: retry_after_ms=$retry_ms"; fail=1; fi
ttl="$(docker exec "$NAME" redis-cli PTTL 'rl:{key_test}:payments')"
if [ "$ttl" -gt 0 ] && [ "$ttl" -le 501000 ]; then echo "PASS: bucket key expires after a full refill period (PTTL ${ttl} ms)"; else echo "FAIL: bucket PTTL=$ttl"; fail=1; fi
# Refill: with 1 token/ms a drained bucket is full again almost immediately.
for _ in 1 2 3; do run token_bucket.lua 'rl:{key_fast}:payments' , 3 1000 1 >/dev/null; done
check "bucket refills over time" "1" "$(run token_bucket.lua 'rl:{key_fast}:payments' , 3 1000 1 | cut -d' ' -f1)"

# --- Idempotency: claim, concurrent duplicate, body mismatch, completion, replay.
K='idem:{0193a1b2-0000-7000-8000-0000000000aa}:order-1001'
check "first request claims the key" "CLAIMED" "$(run idempotency_claim.lua "$K" , fp_abc 30000)"
check "concurrent duplicate sees IN_PROGRESS" "IN_PROGRESS" "$(run idempotency_claim.lua "$K" , fp_abc 30000)"
check "same key, different body is rejected" "FINGERPRINT_MISMATCH" "$(run idempotency_claim.lua "$K" , fp_other 30000)"
check "release refuses a foreign fingerprint" "0" "$(run idempotency_release.lua "$K" , fp_other)"
check "completion is recorded" "1" "$(run idempotency_complete.lua "$K" , fp_abc payment 0193b000-0000-7000-8000-000000000001 201 86400000)"
check "retry replays the stored result" "COMPLETED payment 0193b000-0000-7000-8000-000000000001 201" "$(run idempotency_claim.lua "$K" , fp_abc 30000)"
check "a completed key can't be released" "0" "$(run idempotency_release.lua "$K" , fp_abc)"
ttl="$(docker exec "$NAME" redis-cli PTTL "$K")"
if [ "$ttl" -gt 86000000 ]; then echo "PASS: completed key kept for 24 h"; else echo "FAIL: completed key PTTL=$ttl"; fail=1; fi

# --- Velocity: three attempts from one IP with cards A, B, A -> 3 attempts, 2 distinct cards.
for card in fp_A fp_B fp_A; do
  out="$(run velocity.lua 'fv:{ip:iphash1}:h' 'fv:{ip:iphash1}:d' , 1500 "$card" 600000 90000 1000)"
done
check "velocity: 60m estimate, 24h count, 24h amount, distinct cards in 10 min" "3 3 4500 2" "$out"
ttl="$(docker exec "$NAME" redis-cli TTL 'fv:{ip:iphash1}:h')"
if [ "$ttl" -gt 89000 ]; then echo "PASS: velocity keys expire after 25 h"; else echo "FAIL: velocity TTL=$ttl"; fail=1; fi
# Distinct-member cap bounds memory under attack (cap 3, 5 distinct members -> 3 kept).
for card in c1 c2 c3 c4 c5; do
  out="$(run velocity.lua 'fv:{ip:attacker}:h' 'fv:{ip:attacker}:d' , 100 "$card" 600000 90000 3)"
done
check "velocity distinct set is capped" "3" "$(docker exec "$NAME" redis-cli ZCARD 'fv:{ip:attacker}:d')"

if [ "$fail" -eq 0 ]; then echo "Redis contracts: ALL PASSED"; else echo "Redis contracts: FAILURES"; exit 1; fi
