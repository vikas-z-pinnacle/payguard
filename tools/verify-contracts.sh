#!/usr/bin/env bash
# Verifies every Phase 2 contract. Needs: Java 21, Docker, Node 20+ (for npx).
#   1. Avro schemas compile to Java and follow the evolution rules (ADR-0007)
#   2. OpenAPI specs lint clean (Redocly, redocly.yaml)
#   3. PostgreSQL migrations apply and pass contract tests as each app role (grants + RLS)
#   4. ClickHouse migrations apply; dedup, rollups and row policies behave
#   5. Redis Lua scripts behave
set -euo pipefail
cd "$(dirname "$0")/.."

step() { printf '\n==== %s ====\n' "$1"; }

step "1/5 Avro event schemas"
./gradlew :libs:events:test --console=plain -q
echo "Avro: compiled and convention tests passed"

step "2/5 OpenAPI specs"
npx -y @redocly/cli@2 lint --format=stylish

step "3/5 PostgreSQL schemas"
bash tools/verify-postgres.sh

step "4/5 ClickHouse schemas"
bash tools/verify-clickhouse.sh

step "5/5 Redis Lua scripts"
bash tools/verify-redis.sh

printf '\nAll contracts verified.\n'
