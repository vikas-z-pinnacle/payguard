package com.payguard.common.web;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.interfaces.ECPublicKey;
import java.text.ParseException;
import java.time.Clock;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Verifies the short-lived ES256 internal JWT minted by api-gateway (ADR-0013 §4) on protected
 * paths and exposes the {@link Caller}. Rejects anything else with 401 problem details.
 */
public final class InternalAuthFilter extends OncePerRequestFilter {

    private final ECDSAVerifier verifier;
    private final String issuer;
    private final List<String> protectedPaths;
    private final Clock clock;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public InternalAuthFilter(ECPublicKey gatewayKey, String issuer, List<String> protectedPaths, Clock clock) {
        try {
            this.verifier = new ECDSAVerifier(gatewayKey);
        } catch (JOSEException e) {
            throw new IllegalArgumentException("Invalid gateway public key", e);
        }
        this.issuer = issuer;
        this.protectedPaths = protectedPaths;
        this.clock = clock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return protectedPaths.stream().noneMatch(p -> matcher.match(p, request.getRequestURI()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        try {
            if (header == null || !header.startsWith("Bearer ")) throw new SecurityException("missing token");
            Caller caller = verify(header.substring(7));
            request.setAttribute(Caller.REQUEST_ATTRIBUTE, caller);
        } catch (SecurityException | ParseException | JOSEException | IllegalArgumentException e) {
            writeUnauthorized(request, response);
            return;
        }
        chain.doFilter(request, response);
    }

    private Caller verify(String token) throws ParseException, JOSEException {
        SignedJWT jwt = SignedJWT.parse(token);
        if (!JWSAlgorithm.ES256.equals(jwt.getHeader().getAlgorithm()) || !jwt.verify(verifier)) {
            throw new SecurityException("bad signature");
        }
        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        Date exp = claims.getExpirationTime();
        if (!issuer.equals(claims.getIssuer()) || exp == null || exp.toInstant().isBefore(clock.instant())) {
            throw new SecurityException("expired or wrong issuer");
        }
        String merchant = claims.getStringClaim("merchant_id");
        if (merchant == null) throw new SecurityException("no tenant");
        Boolean live = claims.getBooleanClaim("livemode");
        return new Caller(
                claims.getSubject(),
                UUID.fromString(merchant),
                toSet(claims.getStringListClaim("scopes")),
                toSet(claims.getStringListClaim("roles")),
                claims.getStringClaim("auth_type"),
                live != null && live);
    }

    private static Set<String> toSet(List<String> values) {
        return values == null ? Set.of() : Set.copyOf(new HashSet<>(values));
    }

    private static void writeUnauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType("application/problem+json");
        response.getWriter().write("""
                {"type":"https://docs.payguard.example/errors/unauthorized","title":"Authentication failed",\
                "status":401,"code":"unauthorized","instance":"%s","retryable":false}"""
                .formatted(request.getRequestURI().replace("\"", "")));
    }
}
