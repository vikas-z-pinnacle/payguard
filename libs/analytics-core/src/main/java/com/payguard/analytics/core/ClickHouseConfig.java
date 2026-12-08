package com.payguard.analytics.core;

import com.clickhouse.client.api.Client;
import java.time.Duration;
import java.time.temporal.ChronoUnit;

/**
 * Connection settings for one ClickHouse user. Each service connects with the least-privileged
 * role it needs (analytics/clickhouse/migrations/V004): the ingestor as payguard_ingest,
 * analytics-api as payguard_merchant_reader (row policies) and payguard_ops_reader.
 */
public record ClickHouseConfig(String url, String username, String password, String database,
                               Duration socketTimeout, int maxConnections) {

    public ClickHouseConfig {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("ClickHouse url is required");
        if (database == null) database = "payguard";
        if (socketTimeout == null) socketTimeout = Duration.ofSeconds(30);
        if (maxConnections <= 0) maxConnections = 20;
    }

    public Client newClient(String clientName) {
        return new Client.Builder()
                .addEndpoint(url)
                .setUsername(username)
                .setPassword(password == null ? "" : password)
                .setDefaultDatabase(database)
                .setConnectTimeout(2, ChronoUnit.SECONDS)
                .setSocketTimeout(socketTimeout.toMillis(), ChronoUnit.MILLIS)
                .setMaxConnections(maxConnections)
                .compressServerResponse(true)
                .setClientName(clientName)
                .build();
    }
}
