package com.payguard.gateway;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param upstreams              service name → base URL (payment, ledger, merchant, notification, analytics)
 * @param signingKeyPem          PKCS#8 EC P-256 private key for internal JWTs (secrets manager in production)
 * @param clientCountryHeader    trusted CDN header carrying the client's country (forwarded as X-PayGuard-Ip-Country)
 * @param maxInFlightPerUpstream load-shedding limit per upstream and pod; dashboard traffic may use at most 70 %
 * @param podCount               used to split a merchant's rate limit when Redis is down (per-pod fallback)
 * @param rolesClaim             ID-token claim with platform roles (PLATFORM_ADMIN, OPS_ANALYST)
 */
@ConfigurationProperties("payguard.gateway")
public record GatewayProperties(Map<String, String> upstreams, String signingKeyPem, String issuer, Duration tokenTtl,
                                String clientCountryHeader, int maxInFlightPerUpstream, int podCount, Duration upstreamTimeout,
                                Duration streamTimeout, int maxBodyBytes, String rolesClaim, Duration sessionAbsoluteTimeout,
                                String merchantServiceUrl, String revocationTopic, String kafkaBootstrapServers, String schemaRegistryUrl,
                                boolean revocationConsumerEnabled) {

    public GatewayProperties {
        if (issuer == null) issuer = "payguard-gateway";
        if (tokenTtl == null) tokenTtl = Duration.ofSeconds(60);
        if (clientCountryHeader == null) clientCountryHeader = "CloudFront-Viewer-Country";
        if (maxInFlightPerUpstream <= 0) maxInFlightPerUpstream = 500;
        if (podCount <= 0) podCount = 1;
        if (upstreamTimeout == null) upstreamTimeout = Duration.ofSeconds(10);
        if (streamTimeout == null) streamTimeout = Duration.ofMinutes(31);
        if (maxBodyBytes <= 0) maxBodyBytes = 1_048_576;
        if (rolesClaim == null) rolesClaim = "payguard_roles";
        if (sessionAbsoluteTimeout == null) sessionAbsoluteTimeout = Duration.ofHours(8);
        if (revocationTopic == null) revocationTopic = "merchants.merchant.state.v1";
    }

    public String upstream(String name) {
        String url = upstreams.get(name);
        if (url == null) throw new IllegalStateException("No upstream configured for " + name);
        return url;
    }
}
