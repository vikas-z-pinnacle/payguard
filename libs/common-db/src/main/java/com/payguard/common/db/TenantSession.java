package com.payguard.common.db;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Sets the row-level-security context for the CURRENT transaction (SET LOCAL semantics,
 * ADR-0013). Must be called first inside every transaction; without it the database
 * returns no rows (fail closed).
 */
public class TenantSession {

    private final JdbcClient jdbc;

    public TenantSession(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Normal tenant-scoped work: only this merchant's rows are visible or writable. */
    public void bindMerchant(UUID merchantId) {
        requireTransaction();
        jdbc.sql("SELECT set_config('app.merchant_id', :m, true), set_config('app.cross_tenant', '', true)")
                .param("m", merchantId.toString())
                .query()
                .singleRow();
    }

    /** System work (jobs, consumers, postings) and audited ops reads: all tenants. */
    public void bindCrossTenant() {
        requireTransaction();
        jdbc.sql("SELECT set_config('app.cross_tenant', 'on', true), set_config('app.merchant_id', '', true)")
                .query()
                .singleRow();
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("TenantSession must be bound inside a transaction (SET LOCAL)");
        }
    }
}
