#!/usr/bin/env bash
# Applies every service's Flyway migrations to a fresh PostgreSQL 17 and runs the SQL
# contract tests as each service's application role (so grants and RLS are exercised).
# Usage: tools/verify-postgres.sh        (needs Docker)
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash on Windows: don't rewrite container paths

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HOST_ROOT="$ROOT"
if command -v cygpath >/dev/null 2>&1; then HOST_ROOT="$(cygpath -m "$ROOT")"; fi

NAME=payguard-pg-verify
IMAGE=postgres:17-alpine
COMMON=/repo/libs/common-db/src/main/resources/db/common/V0_1__uuidv7_partitioning_and_tenancy.sql

cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
cleanup

docker run -d --name "$NAME" -e POSTGRES_PASSWORD=postgres -v "$HOST_ROOT:/repo:ro" "$IMAGE" -c wal_level=logical >/dev/null
# The official entrypoint starts a temporary server for init, then restarts: wait until a real connection works.
for _ in $(seq 1 60); do
  docker exec "$NAME" psql -U postgres -h localhost -c 'select 1' >/dev/null 2>&1 && break
  sleep 1
done

docker exec "$NAME" psql -U postgres -h localhost -q -v ON_ERROR_STOP=1 -f /repo/deploy/compose/postgres/00-bootstrap.sql
echo "bootstrap: OK"

# service-dir  database  owner-role  app-role
SERVICES=(
  "payment-service payments payment_owner payment_app"
  "ledger-service ledger ledger_owner ledger_app"
  "merchant-service merchants merchant_owner merchant_app"
  "notification-service notifications notification_owner notification_app"
)

failed=0
for entry in "${SERVICES[@]}"; do
  read -r svc db owner app <<<"$entry"

  migration_args=(-f "$COMMON")
  for f in "$ROOT"/services/"$svc"/src/main/resources/db/migration/V*.sql; do
    migration_args+=(-f "/repo/services/$svc/src/main/resources/db/migration/$(basename "$f")")
  done
  docker exec -e PGPASSWORD="$owner" "$NAME" psql -h localhost -U "$owner" -d "$db" -q -X -v ON_ERROR_STOP=1 \
    "${migration_args[@]}" >/dev/null
  echo "migrated: $db"

  echo "--- contract tests: $db (as $app)"
  set +e
  output="$(docker exec -e PGPASSWORD="$app" "$NAME" psql -h localhost -U "$app" -d "$db" -X \
              -f "/repo/tools/sql-tests/${db}_test.sql" 2>&1)"
  status=$?
  set -e
  echo "$output" | sed -E 's/^psql:[^:]+:[0-9]+: //; s/^NOTICE:  //' | grep -E "PASS|FAIL|ERROR" || true
  if [ "$status" -ne 0 ]; then failed=1; fi
done

if [ "$failed" -eq 0 ]; then
  echo "PostgreSQL contracts: ALL PASSED"
else
  echo "PostgreSQL contracts: FAILURES"
  exit 1
fi
