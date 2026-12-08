package com.payguard.merchant.application;

import com.payguard.common.db.UuidV7;
import com.payguard.merchant.application.MerchantPorts.Keyring;
import com.payguard.merchant.application.MerchantPorts.MerchantEvents;
import com.payguard.merchant.application.MerchantPorts.MerchantStore;
import com.payguard.merchant.application.MerchantPorts.Sealed;
import com.payguard.merchant.application.MerchantPorts.StoredEndpointSecrets;
import com.payguard.merchant.application.MerchantPorts.StoredKey;
import com.payguard.merchant.domain.Access;
import com.payguard.merchant.domain.Access.Permission;
import com.payguard.merchant.domain.ApiKeys;
import com.payguard.merchant.domain.ApiKeys.ApiKey;
import com.payguard.merchant.domain.ApiKeys.Mode;
import com.payguard.merchant.domain.MerchantTypes.BankAccount;
import com.payguard.merchant.domain.MerchantTypes.DomainException;
import com.payguard.merchant.domain.MerchantTypes.Merchant;
import com.payguard.merchant.domain.MerchantTypes.Status;
import com.payguard.merchant.domain.WebhookEndpoints;
import com.payguard.merchant.domain.WebhookEndpoints.WebhookEndpoint;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * API keys, webhook endpoints and bank accounts: everything with a secret. Secrets are sealed by
 * the keyring before they reach the database and are returned in plaintext exactly once to the
 * merchant (creation/rotation) and otherwise only over the internal API (ADR-0013 §2).
 */
public class CredentialService {

    private final MerchantStore store;
    private final MerchantEvents events;
    private final Keyring keyring;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public CredentialService(MerchantStore store, MerchantEvents events, Keyring keyring, TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.events = events;
        this.keyring = keyring;
        this.tx = tx;
        this.clock = clock;
    }

    // ---- API keys --------------------------------------------------------------------------

    public List<ApiKey> keys(Access access) {
        access.require(Permission.READ_KEYS);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            return store.keys(access.merchantId());
        });
    }

    public ApiKeys.Issued createKey(Access access, Mode mode, List<String> scopes, String description, Instant expiresAt) {
        access.require(mode == Mode.live ? Permission.MANAGE_LIVE_KEYS : Permission.MANAGE_TEST_KEYS);
        ApiKeys.Issued issued = ApiKeys.issue(access.merchantId(), mode, scopes, description, expiresAt, access.actor(), clock.instant(), random);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            Merchant m = store.findMerchant(access.merchantId()).orElseThrow(MerchantService::notFound);
            if (m.status() == Status.CLOSED) throw new DomainException("merchant_closed", "This merchant is closed.");
            store.insertKey(issued.key(), keyring.seal(issued.secret().getBytes(StandardCharsets.UTF_8), keyContext(issued.key().id())));
            events.audit(access.actor(), "api_key.created", "api_key", issued.key().id(), access.merchantId(),
                    Map.of("mode", mode.name(), "scopes", String.join(",", issued.key().scopes())));
            return issued;
        });
    }

    public ApiKey revokeKey(Access access, String keyId) {
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            ApiKey key = store.findKey(keyId).map(StoredKey::key).filter(k -> k.merchantId().equals(access.merchantId()))
                    .orElseThrow(() -> new DomainException("api_key_not_found", "No such API key."));
            access.require(key.mode() == Mode.live ? Permission.MANAGE_LIVE_KEYS : Permission.MANAGE_TEST_KEYS);
            if (key.status() == ApiKeys.Status.REVOKED) return key;
            ApiKey revoked = key.revoke(clock.instant());
            store.updateKeyStatus(revoked);
            // Gateways drop cached credentials when they see the id in MerchantState (seconds, not the 5-min cache TTL).
            Merchant m = store.findMerchant(access.merchantId()).orElseThrow();
            events.merchantState(m, store.keysRevokedSince(m.id(), clock.instant().minus(MerchantService.REVOCATION_WINDOW)));
            events.audit(access.actor(), "api_key.revoked", "api_key", keyId, access.merchantId(), Map.of());
            return revoked;
        });
    }

    /** Internal (gateway only): key, merchant state and plaintext secret. */
    public record KeyCredentials(ApiKey key, ApiKeys.Status effectiveStatus, String secret, Merchant merchant) {}

    public Optional<KeyCredentials> keyCredentials(String keyId) {
        return tx.execute(s -> {
            store.bindSystem();
            return store.findKey(keyId).map(stored -> {
                Merchant m = store.findMerchant(stored.key().merchantId()).orElseThrow();
                String secret = new String(keyring.open(stored.secret(), keyContext(keyId)), StandardCharsets.UTF_8);
                return new KeyCredentials(stored.key(), stored.key().effectiveStatus(clock.instant()), secret, m);
            });
        });
    }

    // ---- Webhook endpoints ----------------------------------------------------------------

    public List<WebhookEndpoint> endpoints(Access access) {
        access.require(Permission.READ_KEYS);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            return store.endpoints(access.merchantId());
        });
    }

    public record EndpointWithSecret(WebhookEndpoint endpoint, String signingSecret) {}

    public EndpointWithSecret createEndpoint(Access access, String url, List<String> events, String description) {
        access.require(Permission.MANAGE_WEBHOOKS);
        WebhookEndpoint ep = WebhookEndpoints.create(UuidV7.generate(clock), access.merchantId(), url, events, description, clock.instant());
        String secret = WebhookEndpoints.newSigningSecret(random);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            store.findMerchant(access.merchantId()).orElseThrow(MerchantService::notFound);
            store.insertEndpoint(ep, keyring.seal(secret.getBytes(StandardCharsets.UTF_8), endpointContext(ep.id())));
            this.events.endpointState(ep);
            this.events.audit(access.actor(), "webhook_endpoint.created", "webhook_endpoint", ep.id().toString(), access.merchantId(),
                    Map.of("url", ep.url()));
            return new EndpointWithSecret(ep, secret);
        });
    }

    public WebhookEndpoint updateEndpoint(Access access, UUID endpointId, String url, List<String> events, WebhookEndpoints.Status status,
                                          String description) {
        access.require(Permission.MANAGE_WEBHOOKS);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            WebhookEndpoint current = endpoint(access, endpointId);
            WebhookEndpoint updated = current.update(url, events, status, description, clock.instant());
            if (!store.updateEndpoint(updated, current.version())) throw new DomainException("version_mismatch", "Concurrent change; retry.");
            WebhookEndpoint saved = endpoint(access, endpointId);
            this.events.endpointState(saved);
            this.events.audit(access.actor(), "webhook_endpoint.updated", "webhook_endpoint", endpointId.toString(), access.merchantId(),
                    Map.of("status", saved.status().name()));
            return saved;
        });
    }

    public void deleteEndpoint(Access access, UUID endpointId) {
        access.require(Permission.MANAGE_WEBHOOKS);
        tx.executeWithoutResult(s -> {
            store.bindMerchant(access.merchantId());
            WebhookEndpoint current = endpoint(access, endpointId);
            WebhookEndpoint deleted = current.deleted(clock.instant());
            if (!store.updateEndpoint(deleted, current.version())) throw new DomainException("version_mismatch", "Concurrent change; retry.");
            events.endpointDeleted(deleted);
            events.audit(access.actor(), "webhook_endpoint.deleted", "webhook_endpoint", endpointId.toString(), access.merchantId(), Map.of());
        });
    }

    public record Rotation(String signingSecret, Instant previousSecretExpiresAt) {}

    public Rotation rotateSecret(Access access, UUID endpointId, Duration overlap) {
        access.require(Permission.MANAGE_WEBHOOKS);
        String secret = WebhookEndpoints.newSigningSecret(random);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            WebhookEndpoint current = endpoint(access, endpointId);
            WebhookEndpoint rotated = current.rotated(overlap, clock.instant());
            Sealed sealed = keyring.seal(secret.getBytes(StandardCharsets.UTF_8), endpointContext(endpointId));
            if (!store.rotateEndpointSecret(rotated, sealed, current.version())) throw new DomainException("version_mismatch", "Concurrent change; retry.");
            events.endpointState(endpoint(access, endpointId));
            events.audit(access.actor(), "webhook_endpoint.secret_rotated", "webhook_endpoint", endpointId.toString(), access.merchantId(),
                    Map.of("overlap_seconds", Long.toString(overlap.toSeconds())));
            return new Rotation(secret, rotated.previousSecretExpiresAt() == null ? clock.instant() : rotated.previousSecretExpiresAt());
        });
    }

    /** Internal (notification-service only): signing secrets; the previous one only while its overlap lasts. */
    public record SigningSecrets(UUID endpointId, int secretVersion, String current, String previous, Instant previousExpiresAt) {}

    public Optional<SigningSecrets> signingSecrets(UUID endpointId) {
        return tx.execute(s -> {
            store.bindSystem();
            return store.findEndpointSecrets(endpointId)
                    .filter(e -> e.endpoint().status() != WebhookEndpoints.Status.DELETED)
                    .map(e -> {
                        String context = endpointContext(endpointId);
                        String current = new String(keyring.open(e.current(), context), StandardCharsets.UTF_8);
                        Instant expires = e.endpoint().previousSecretExpiresAt();
                        String previous = null;
                        if (e.previousCiphertext() != null && expires != null && expires.isAfter(clock.instant())) {
                            previous = new String(keyring.open(new Sealed(e.previousCiphertext(), e.current().kekId()), context), StandardCharsets.UTF_8);
                        }
                        return new SigningSecrets(endpointId, e.endpoint().secretVersion(), current, previous, previous == null ? null : expires);
                    });
        });
    }

    private WebhookEndpoint endpoint(Access access, UUID endpointId) {
        return store.findEndpoint(access.merchantId(), endpointId).filter(e -> e.status() != WebhookEndpoints.Status.DELETED)
                .orElseThrow(() -> new DomainException("endpoint_not_found", "No such webhook endpoint."));
    }

    // ---- Bank accounts --------------------------------------------------------------------

    public BankAccount addBankAccount(Access access, String country, String currency, String holderName, String accountNumber,
                                      String routingCode) {
        access.require(Permission.MANAGE_BANK_ACCOUNTS);
        String last4 = BankAccount.validate(country, currency, holderName, accountNumber, routingCode);
        BankAccount account = new BankAccount(UuidV7.generate(clock), access.merchantId(), country, currency, last4, routingCode,
                "PENDING_VERIFICATION", clock.instant());
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            store.findMerchant(access.merchantId()).orElseThrow(MerchantService::notFound);
            String context = "bank_account:" + account.id();
            store.insertBankAccount(account, keyring.seal(holderName.getBytes(StandardCharsets.UTF_8), context),
                    keyring.seal(accountNumber.getBytes(StandardCharsets.UTF_8), context));
            events.audit(access.actor(), "bank_account.added", "bank_account", account.id().toString(), access.merchantId(),
                    Map.of("last4", last4, "currency", currency));
            return account;
        });
    }

    public List<BankAccount> bankAccounts(Access access) {
        access.require(Permission.READ_SETTINGS);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            return store.bankAccounts(access.merchantId());
        });
    }

    /** Ops: mark verified after the micro-deposit / penny-drop check. */
    public BankAccount verifyBankAccount(Access access, UUID bankAccountId) {
        access.require(Permission.PLATFORM_ADMIN);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            store.findBankAccount(access.merchantId(), bankAccountId)
                    .orElseThrow(() -> new DomainException("bank_account_not_found", "No such bank account."));
            store.updateBankAccountStatus(access.merchantId(), bankAccountId, "VERIFIED");
            events.audit(access.actor(), "bank_account.verified", "bank_account", bankAccountId.toString(), access.merchantId(), Map.of());
            return store.findBankAccount(access.merchantId(), bankAccountId).orElseThrow();
        });
    }

    /** Internal (payment-service): masked bank account for a payout. */
    public Optional<BankAccount> bankAccountForPayout(UUID merchantId, UUID bankAccountId) {
        return tx.execute(s -> {
            store.bindMerchant(merchantId);
            return store.findBankAccount(merchantId, bankAccountId);
        });
    }

    static String keyContext(String keyId) {
        return "api_key:" + keyId;
    }

    static String endpointContext(UUID endpointId) {
        return "webhook_endpoint:" + endpointId;
    }
}
