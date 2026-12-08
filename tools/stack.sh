#!/usr/bin/env bash
# Local full stack (deploy/compose). Usage: tools/stack.sh up | seed [payments] | down | status | logs <service>
#   up     build and start everything, wait until ready
#   seed   demo data through the real flows (needs `cd dashboard-web && npm ci && npx playwright install chromium`):
#          the full-stack journey onboards a merchant, creates an API key and takes a payment, then N more signed
#          payments (default 500) fill the dashboard. Re-running adds more payments to the same merchant.
#   down   stop and delete all data (volumes)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
COMPOSE=(docker compose -f "$ROOT/deploy/compose/docker-compose.yml")
SERVICES=(merchant-service fraud-service ledger-service payment-service notification-service analytics-ingestor analytics-api api-gateway)

case "${1:-up}" in
  up)
    "$ROOT/tools/dev-keys.sh"
    (cd "$ROOT" && ./gradlew --console=plain -q $(printf ':services:%s:bootJar ' "${SERVICES[@]}"))
    "${COMPOSE[@]}" build
    "${COMPOSE[@]}" up -d
    echo "waiting for the stack (first start migrates databases and imports the Keycloak realm)..."
    for _ in $(seq 1 120); do
      init="$("${COMPOSE[@]}" ps -a --format '{{.Service}} {{.State}} {{.ExitCode}}' connect-init 2>/dev/null || true)"
      dash="$("${COMPOSE[@]}" ps --format '{{.Health}}' dashboard 2>/dev/null || true)"
      case "$init" in *exited\ 0*) [ "$dash" = healthy ] && { echo "PayGuard is up: http://localhost:8088 (ops/ops, merchant/merchant)"; exit 0; } ;;
                      *exited*) echo "connect-init failed:"; "${COMPOSE[@]}" logs connect-init; exit 1 ;; esac
      sleep 5
    done
    echo "timed out; see: tools/stack.sh status"; exit 1 ;;
  seed)
    (cd "$ROOT/dashboard-web" && npx playwright test -c playwright.fullstack.config.ts --reporter=line)
    KEYFILE="$ROOT/deploy/compose/.e2e-key.json"
    key="$(node -e "console.log(require(process.argv[1]).keyId)" "$KEYFILE")"
    secret="$(node -e "console.log(require(process.argv[1]).secret)" "$KEYFILE")"
    node "$ROOT/tools/loadgen/payguard.mjs" payments --key "$key" --secret "$secret" --count "${2:-500}" --concurrency 4
    echo "Seeded. Sign in at http://localhost:8088 as merchant/merchant (merchant view) or ops/ops (platform view)." ;;
  down) "${COMPOSE[@]}" down -v --remove-orphans ;;
  status) "${COMPOSE[@]}" ps -a ;;
  logs) "${COMPOSE[@]}" logs --tail=200 "${2:?service}" ;;
  *) echo "usage: $0 up|seed [payments]|down|status|logs <service>"; exit 2 ;;
esac
