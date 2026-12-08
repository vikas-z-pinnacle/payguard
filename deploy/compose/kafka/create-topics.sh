#!/bin/sh
# Topics from docs/05-event-catalog.md. Local: 3 partitions, RF 1 (production: 12-48 partitions, RF 3, min.insync 2).
set -eu
B="${BOOTSTRAP:-kafka:9092}"
T=/opt/kafka/bin/kafka-topics.sh
until $T --bootstrap-server "$B" --list >/dev/null 2>&1; do echo "waiting for Kafka..."; sleep 2; done
create() { $T --bootstrap-server "$B" --create --if-not-exists --topic "$1" --partitions 3 --replication-factor 1 ${2:-}; }
create payments.payment.events.v1 "--config retention.ms=604800000"
create payments.payout.events.v1 "--config retention.ms=604800000"
create ledger.posting.events.v1 "--config retention.ms=2592000000"
create fraud.decision.events.v1 "--config retention.ms=604800000"
create notifications.webhook-delivery.events.v1 "--config retention.ms=604800000"
create audit.event.events.v1 "--config retention.ms=2592000000"
create merchants.merchant.state.v1 "--config cleanup.policy=compact"
create merchants.webhook-endpoint.state.v1 "--config cleanup.policy=compact"
# Debezium heartbeat tombstones (keep replication slots moving on quiet databases; ADR-0028 §9). Stays near-empty.
create cdc.heartbeat.v1 "--config cleanup.policy=compact --config delete.retention.ms=3600000"
for t in payments.payment.events.v1 ledger.posting.events.v1 fraud.decision.events.v1 notifications.webhook-delivery.events.v1 \
         merchants.merchant.state.v1 merchants.webhook-endpoint.state.v1 payments.payout.events.v1; do
  create "$t.dlt" "--config retention.ms=2592000000"
done
$T --bootstrap-server "$B" --list
