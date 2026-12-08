package com.payguard.gateway.edge;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.security.KeyFactory;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * Mints the short-lived ES256 internal JWT every upstream trusts (ADR-0013 §4). Services take the
 * tenant, roles and scopes only from this token; nothing a client sends is forwarded as identity.
 */
public final class InternalTokenMinter {

    /** What the gateway asserts about the caller. {@code merchantId} is all-zero for ops acting platform-wide. */
    public record Identity(String subject, UUID merchantId, List<String> scopes, List<String> roles, String authType, boolean livemode) {}

    private final ECDSASigner signer;
    private final String issuer;
    private final Duration ttl;
    private final Clock clock;

    public InternalTokenMinter(String pkcs8Pem, String issuer, Duration ttl, Clock clock) {
        try {
            String base64 = pkcs8Pem.replaceAll("-----(BEGIN|END) PRIVATE KEY-----", "").replaceAll("\\s", "");
            ECPrivateKey key = (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
            this.signer = new ECDSASigner(key);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid gateway signing key (PKCS#8 EC P-256 PEM expected)", e);
        }
        this.issuer = issuer;
        this.ttl = ttl;
        this.clock = clock;
    }

    public String mint(Identity id) {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(id.subject())
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(clock.instant()))
                .expirationTime(Date.from(clock.instant().plus(ttl)))
                .claim("merchant_id", id.merchantId().toString())
                .claim("scopes", id.scopes())
                .claim("roles", id.roles())
                .claim("auth_type", id.authType())
                .claim("livemode", id.livemode())
                .build();
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).build(), claims);
            jwt.sign(signer);
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("Could not sign internal token", e);
        }
    }
}
