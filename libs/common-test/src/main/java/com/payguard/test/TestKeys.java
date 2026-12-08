package com.payguard.test;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Throwaway EC P-256 keys for tests: one plays the api-gateway (internal JWTs), one the card
 * vault (signed token metadata, ADR-0022 §5).
 */
public final class TestKeys {

    public static final ECKey GATEWAY = generate();
    public static final ECKey VAULT = generate();

    private TestKeys() {}

    private static ECKey generate() {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID(UUID.randomUUID().toString()).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String publicKeyPem(ECKey key) {
        try {
            String base64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.toECPublicKey().getEncoded());
            return "-----BEGIN PUBLIC KEY-----\n" + base64 + "\n-----END PUBLIC KEY-----";
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** PKCS#8 PEM of a private key (what the gateway is configured with). Test keys only. */
    public static String privateKeyPem(ECKey key) {
        try {
            String base64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.toECPrivateKey().getEncoded());
            return "-----BEGIN PRIVATE KEY-----\n" + base64 + "\n-----END PRIVATE KEY-----";
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Internal JWT as api-gateway would mint it for a merchant API key. */
    public static String merchantToken(UUID merchantId, List<String> scopes) {
        return sign(GATEWAY, new JWTClaimsSet.Builder()
                .issuer("payguard-gateway")
                .subject("pk_test_TestKey0000000000000000")
                .claim("merchant_id", merchantId.toString())
                .claim("scopes", scopes)
                .claim("roles", List.of())
                .claim("auth_type", "api_key")
                .claim("livemode", false)
                .expirationTime(Date.from(Instant.now().plusSeconds(60)))
                .build());
    }

    /** All-zero tenant: what the gateway puts in {@code merchant_id} for ops users acting platform-wide. */
    public static final UUID PLATFORM = new UUID(0L, 0L);

    /** Internal JWT as the gateway (BFF) mints it for a signed-in dashboard user. */
    public static String dashboardToken(String userSub, UUID merchantId, List<String> roles) {
        return sign(GATEWAY, new JWTClaimsSet.Builder()
                .issuer("payguard-gateway")
                .subject(userSub)
                .claim("merchant_id", merchantId.toString())
                .claim("scopes", List.of())
                .claim("roles", roles)
                .claim("auth_type", "session")
                .claim("livemode", true)
                .expirationTime(Date.from(Instant.now().plusSeconds(60)))
                .build());
    }

    /** Vault-signed card metadata for a token. */
    public static String cardMetadata(String token, Map<String, Object> card) {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .issuer("test-vault")
                .claim("token", token)
                .expirationTime(Date.from(Instant.now().plusSeconds(900)));
        card.forEach(claims::claim);
        return sign(VAULT, claims.build());
    }

    public static String sign(ECKey key, JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID()).build(), claims);
            jwt.sign(new ECDSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
