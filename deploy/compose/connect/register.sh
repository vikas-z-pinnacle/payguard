#!/bin/sh
# Registers (or updates) the outbox connectors. Idempotent: PUT /connectors/<name>/config.
set -eu
CONNECT="${CONNECT_URL:-http://connect:8083}"
until curl -fsS "$CONNECT/connectors" >/dev/null; do echo "waiting for Kafka Connect..."; sleep 3; done
for f in /connectors/*.json; do
  name="$(basename "$f" .json)"
  code="$(curl -sS -o /tmp/resp -w '%{http_code}' -X PUT -H 'Content-Type: application/json' --data @"$f" "$CONNECT/connectors/$name/config")"
  echo "$name -> HTTP $code"; [ "$code" -lt 300 ] || { cat /tmp/resp; exit 1; }
done
# Wait until every connector task is RUNNING (a misconfigured connector fails here, not silently later).
for f in /connectors/*.json; do
  name="$(basename "$f" .json)"
  for _ in $(seq 1 30); do
    state="$(curl -fsS "$CONNECT/connectors/$name/status" | sed -n 's/.*"tasks":\[{"id":0,"state":"\([A-Z]*\)".*/\1/p')"
    [ "$state" = "RUNNING" ] && { echo "$name RUNNING"; break; }
    sleep 2
  done
  [ "$state" = "RUNNING" ] || { curl -sS "$CONNECT/connectors/$name/status"; exit 1; }
done
