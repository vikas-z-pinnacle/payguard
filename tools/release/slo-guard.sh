#!/usr/bin/env bash
# Post-deploy guard (cd.yml): watches the payment-API error budget for N seconds after a production
# deploy and rolls the release back on a fast burn (ADR-0019: 14.4x burn over 5 min pages; here it rolls back).
#   tools/release/slo-guard.sh <helm-release> <seconds>      (needs PROMETHEUS_URL and kubectl/helm context)
set -euo pipefail
RELEASE="${1:?release}"; DURATION="${2:-600}"
PROM="${PROMETHEUS_URL:?PROMETHEUS_URL is required}"
SLO=0.9995                   # payment API availability SLO (ADR-0019)
FAST_BURN=14.4               # x budget: exhausts a 30-day budget in ~2 days
QUERY='sum(rate(http_server_requests_seconds_count{service="api-gateway",uri=~"/v1/.*",status=~"5.."}[5m]))
       / clamp_min(sum(rate(http_server_requests_seconds_count{service="api-gateway",uri=~"/v1/.*"}[5m])), 1e-9)'
end=$(( $(date +%s) + DURATION ))
while [ "$(date +%s)" -lt "$end" ]; do
  ratio="$(curl -fsS --get "$PROM/api/v1/query" --data-urlencode "query=$QUERY" | jq -r '.data.result[0].value[1] // "0"')"
  burn="$(awk -v r="$ratio" -v slo="$SLO" 'BEGIN { printf "%.2f", r / (1 - slo) }')"
  echo "$(date -u +%H:%M:%S) 5xx ratio=$ratio burn=${burn}x"
  if awk -v b="$burn" -v t="$FAST_BURN" 'BEGIN { exit !(b > t) }'; then
    echo "Fast error-budget burn after deploy: rolling back $RELEASE"
    helm rollback "$RELEASE" -n payguard --wait --timeout 15m
    exit 1
  fi
  sleep 30
done
echo "SLO guard passed for $DURATION s"
