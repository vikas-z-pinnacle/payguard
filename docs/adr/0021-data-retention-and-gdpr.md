# ADR-0021: Data retention, PII minimisation and GDPR handling

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
PayGuard processes personal data about merchants' customers (email, phone, name, billing address, IP address, device id) and is subject to GDPR (A10). Financial and anti-money-laundering rules require keeping transaction and ledger records for years (A11), which limits the right to erasure (GDPR Art. 17(3)(b): legal obligation).

## Decision

**1. Minimise what we hold**
- No PAN/CVV (ADR-0013). Cards are represented by a vault token and a fingerprint.
- Fraud features use **keyed hashes** (HMAC with a rotating secret) of email, phone, IP and device id, never the raw values.

**2. Keep PII in one place**
- Raw PII lives only in payment-service Postgres, in encrypted columns (envelope encryption) plus keyed-hash lookup columns.
- **Kafka events and ClickHouse carry no raw PII**: only hashes and coarse derived values (country, card brand, device type). Erasure therefore never requires rewriting Kafka or ClickHouse.

**3. Retention**

| Store | Data | Retention |
| --- | --- | --- |
| payment-service Postgres | payments, attempts | 180 days hot, then archive (Parquet, encrypted) for the legal period |
| ledger | entries | 90 days hot; 7 years in WORM archive |
| Kafka | events | 7–30 days by topic |
| ClickHouse | events | 13 months raw; aggregates 5 years |
| redis | all | ≤ 25 h by TTL |
| Logs / traces | operational | 30 days / 7 days; PII masked at source |
| Audit logs | security | 1 year searchable, 7 years archive |

**4. Erasure requests** (via merchant/ops API)
- PII fields of the data subject's payments are **crypto-shredded**: each customer record's PII is encrypted with a per-customer data key, and deleting the key makes every copy, including archives and backups, unreadable.
- Records needed for legal retention keep their non-personal fields (amounts, dates, merchant, hashes).

**5. Access requests:** export from payment-service by keyed-hash lookup.

## Consequences
- Positive: erasure is cheap and complete (key deletion); analytics stores stay outside most GDPR workflows.
- Negative: per-customer keys add a key-management dependency (cached data keys, KMS cost); hashed identifiers in analytics limit some ad-hoc analysis.
- **Gave up:** raw PII in analytics (e.g. searching ClickHouse by customer email; ops must look up the hash via payment-service).
