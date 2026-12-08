#!/bin/bash
# Runs at the first start of the ClickHouse container: the production migrations, then local users
# with the roles from V004 (passwords from the secrets manager in real environments).
set -euo pipefail
ch() { clickhouse client --user "$CLICKHOUSE_USER" --password "$CLICKHOUSE_PASSWORD" "$@"; }
for f in /migrations/V*.sql; do echo "migrating $(basename "$f")"; ch --multiquery < "$f"; done
ch --multiquery <<'SQL'
CREATE USER IF NOT EXISTS ingest IDENTIFIED BY 'ingest_pw';
GRANT payguard_ingest TO ingest;
SET DEFAULT ROLE payguard_ingest TO ingest;
CREATE USER IF NOT EXISTS merchant_api IDENTIFIED BY 'merchant_api_pw';
GRANT payguard_merchant_reader TO merchant_api;
SET DEFAULT ROLE payguard_merchant_reader TO merchant_api;
CREATE USER IF NOT EXISTS ops_api IDENTIFIED BY 'ops_api_pw';
GRANT payguard_ops_reader TO ops_api;
SET DEFAULT ROLE payguard_ops_reader TO ops_api;
SQL
