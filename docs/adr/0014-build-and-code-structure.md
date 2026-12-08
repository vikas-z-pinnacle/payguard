# ADR-0014: Gradle multi-module build; hexagonal services; JdbcClient over JPA

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
Eight Java services share event schemas, security code, error handling and test fixtures. Each service has rich domain logic (state machines, ledger invariants, fraud rules) that must be testable without infrastructure. The hot paths (payment creation, ledger posting) need predictable SQL.

## Decisions

### Build: Gradle (Kotlin DSL) multi-module, one repository
| Option | Pros | Cons |
| --- | --- | --- |
| Maven multi-module | Ubiquitous in enterprises, declarative | Slower multi-module builds (no build cache by default), plugin-heavy customisation, convention sharing via parent POM inheritance only |
| **Gradle** | Incremental builds + build cache (only changed services rebuild and retest); **convention plugins** (`build-logic/`) share Java 21, testing, SpotBugs and Jib setup without inheritance; version catalog (`gradle/libs.versions.toml`) | Steeper learning curve; build scripts are code |

**Gradle**, via the wrapper (no local install needed). Shared libraries in `libs/`:
- `events`: Avro schemas and generated classes;
- `common-security`: HMAC, internal JWT, tenant context;
- `common-web`: RFC 7807 errors, correlation id, validation;
- `common-kafka`: consumer error handling, idempotent-consumer inbox;
- `common-test`: Testcontainers fixtures.

Shared libraries carry **no business logic**, to avoid a distributed monolith.

### Code: hexagonal architecture + DDD tactical patterns, per service
```
com.payguard.<service>
├── domain/          aggregates, value objects (Money, MerchantId), domain events, domain services. No Spring, no SQL.
├── application/     use cases (one class per command/query), ports (interfaces) for everything external
├── adapter/
│   ├── in/web       REST controllers, request/response DTOs, OpenAPI-generated interfaces
│   ├── in/kafka     listeners
│   ├── out/persistence  JdbcClient repositories, outbox writer
│   ├── out/kafka    direct producers (rare: outbox is preferred)
│   └── out/http     clients for other services (Resilience4j-wrapped)
└── config/          Spring wiring only
```
The dependency rule (`adapter → application → domain`, never the reverse) is enforced by **ArchUnit tests** in every service. The domain is tested with plain JUnit (milliseconds); adapters with Testcontainers.

### Persistence: Spring `JdbcClient` + hand-written SQL, not JPA/Hibernate
- Reasons:
  - hot paths need exact control (one insert, one conditional update with a version check: `UPDATE … WHERE id = ? AND version = ?`);
  - partitioned tables, `SET LOCAL` for RLS and `FOR UPDATE SKIP LOCKED` are first-class in SQL and awkward in JPA;
  - no lazy-loading or dirty-checking surprises;
  - aggregates are small, so mapping code is modest.
- **Gave up:** JPA's automatic mapping and change tracking, so there is more mapping code. We accept it for predictability.

### Platform versions
- Java 21 LTS.
- Spring Boot 3.5.x (latest 3.x line, per the brief).
- Flyway for Postgres migrations; versioned SQL files applied by a migration job for ClickHouse.
- Container images built with Jib (no Dockerfile needed for Java services; distroless base, non-root).

## Consequences
- Positive: fast, cached CI builds; uniform service layout; domain logic testable in isolation; SQL is reviewable.
- Negative: Gradle expertise needed; more boilerplate than JPA.
