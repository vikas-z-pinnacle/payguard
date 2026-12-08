package com.payguard.merchant.adapter.in.web;

import com.payguard.merchant.application.CredentialService;
import com.payguard.merchant.application.CredentialService.KeyCredentials;
import com.payguard.merchant.application.MerchantPorts.Membership;
import com.payguard.merchant.application.MerchantService;
import com.payguard.merchant.domain.MerchantTypes.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * contracts/openapi/internal/merchant-internal-v1.yaml. Returns decrypted secrets: reachable only
 * by named mesh identities (Linkerd authorization policy, ADR-0013 §4); every call is logged to
 * the audit logger, never with the secret.
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalApi {

    private static final Logger audit = LoggerFactory.getLogger("payguard.audit");

    private final CredentialService credentials;
    private final MerchantService merchants;

    public InternalApi(CredentialService credentials, MerchantService merchants) {
        this.credentials = credentials;
        this.merchants = merchants;
    }

    record Credentials(String keyId, UUID merchantId, String mode, List<String> scopes, String status, String secret, Instant expiresAt,
                       String merchantStatus, int rateLimitPerSecond) {}

    record SigningSecrets(UUID endpointId, int secretVersion, String current, String previous, Instant previousExpiresAt) {}

    record BankAccount(UUID bankAccountId, UUID merchantId, String currency, String last4, String status) {}

    record MembershipDto(UUID merchantId, String displayName, String role) {}

    @GetMapping("/api-keys/{keyId}/credentials")
    public ResponseEntity<Credentials> keyCredentials(@PathVariable String keyId) {
        audit.info("action=api_key.credentials_read key_id={}", keyId);
        KeyCredentials c = credentials.keyCredentials(keyId)
                .orElseThrow(() -> new DomainException("api_key_not_found", "No such API key."));
        return noStore(new Credentials(c.key().id(), c.key().merchantId(), c.key().mode().name(), c.key().scopes(),
                c.effectiveStatus().name(), c.secret(), c.key().expiresAt(), c.merchant().status().name(), c.merchant().rateLimitPerSecond()));
    }

    @GetMapping("/webhook-endpoints/{endpointId}/signing-secrets")
    public ResponseEntity<SigningSecrets> signingSecrets(@PathVariable String endpointId) {
        UUID id = Dtos.uuid(endpointId, "endpoint_id");
        audit.info("action=webhook_endpoint.secrets_read endpoint_id={}", id);
        CredentialService.SigningSecrets s = credentials.signingSecrets(id)
                .orElseThrow(() -> new DomainException("endpoint_not_found", "No such webhook endpoint."));
        return noStore(new SigningSecrets(s.endpointId(), s.secretVersion(), s.current(), s.previous(), s.previousExpiresAt()));
    }

    @GetMapping("/merchants/{merchantId}/bank-accounts/{bankAccountId}")
    public BankAccount bankAccount(@PathVariable String merchantId, @PathVariable String bankAccountId) {
        UUID m = Dtos.uuid(merchantId, "merchant_id");
        return credentials.bankAccountForPayout(m, Dtos.uuid(bankAccountId, "bank_account_id"))
                .map(a -> new BankAccount(a.id(), a.merchantId(), a.currency(), a.last4(), a.status()))
                .orElseThrow(() -> new DomainException("bank_account_not_found", "No such bank account."));
    }

    @GetMapping("/members/{subject}/merchants")
    public List<MembershipDto> memberships(@PathVariable String subject) {
        List<Membership> list = merchants.memberships(subject);
        return list.stream().map(m -> new MembershipDto(m.merchantId(), m.displayName(), m.role())).toList();
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
