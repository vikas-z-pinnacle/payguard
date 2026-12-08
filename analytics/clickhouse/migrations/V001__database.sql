-- PayGuard analytics database (CQRS read side; ADR-0011, ADR-0023).
-- Engines are written as plain MergeTree family: on ClickHouse Cloud they run as
-- SharedMergeTree (replicated automatically). The self-managed fallback rewrites them
-- to Replicated* with ON CLUSTER in its migration runner.
CREATE DATABASE IF NOT EXISTS payguard;
