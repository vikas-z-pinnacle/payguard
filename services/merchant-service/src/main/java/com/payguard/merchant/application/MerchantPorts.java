package com.payguard.merchant.application;

import com.payguard.merchant.domain.ApiKeys.ApiKey;
import com.payguard.merchant.domain.MerchantTypes.BankAccount;
import com.payguard.merchant.domain.MerchantTypes.Merchant;
import com.payguard.merchant.domain.WebhookEndpoints.WebhookEndpoint;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class MerchantPorts {

    private MerchantPorts() {}

    /** Envelope encryption (KMS in production). {@code context} is bound as AAD so ciphertexts can't be swapped between rows. */
    public interface Keyring {
        Sealed seal(byte[] plaintext, String context);

        byte[] open(Sealed sealed, String context);
    }

    public record Sealed(byte[] ciphertext, String kekId) {}

    public record Membership(UUID merchantId, String displayName, String role) {}

    /** Credentials row for the gateway (secret still sealed). */
    public record StoredKey(ApiKey key, Sealed secret) {}

    public record StoredEndpointSecrets(WebhookEndpoint endpoint, Sealed current, byte[] previousCiphertext) {}

    public record StoredBankAccount(BankAccount account) {}

    /**
     * Persistence. Every method runs inside the caller's transaction; {@link #bindMerchant} or
     * {@link #bindSystem} must be called first (row-level security, ADR-0013).
     */
    public interface MerchantStore {
        void bindMerchant(UUID merchantId);

        void bindSystem();

        void insertMerchant(Merchant m);

        Optional<Merchant> findMerchant(UUID id);

        /** Optimistic update: false if {@code expectedVersion} is stale. */
        boolean updateMerchant(Merchant m, int expectedVersion);

        void addMember(UUID merchantId, String subject, String role, String createdBy);

        List<Membership> memberships(String subject);

        void insertKey(ApiKey key, Sealed secret);

        List<ApiKey> keys(UUID merchantId);

        Optional<StoredKey> findKey(String keyId);

        void updateKeyStatus(ApiKey key);

        List<String> keysRevokedSince(UUID merchantId, Instant since);

        void insertEndpoint(WebhookEndpoint endpoint, Sealed secret);

        List<WebhookEndpoint> endpoints(UUID merchantId);

        Optional<WebhookEndpoint> findEndpoint(UUID merchantId, UUID endpointId);

        Optional<StoredEndpointSecrets> findEndpointSecrets(UUID endpointId);

        boolean updateEndpoint(WebhookEndpoint endpoint, int expectedVersion);

        /** Rotation: current secret becomes previous (until {@code endpoint.previousSecretExpiresAt}). */
        boolean rotateEndpointSecret(WebhookEndpoint endpoint, Sealed newSecret, int expectedVersion);

        void insertBankAccount(BankAccount account, Sealed holderName, Sealed accountNumber);

        List<BankAccount> bankAccounts(UUID merchantId);

        Optional<BankAccount> findBankAccount(UUID merchantId, UUID bankAccountId);

        void updateBankAccountStatus(UUID merchantId, UUID bankAccountId, String status);
    }

    /** Events, written to the outbox in the same transaction as the change (ADR-0005). */
    public interface MerchantEvents {
        void merchantState(Merchant merchant, List<String> recentlyRevokedKeyIds);

        void endpointState(WebhookEndpoint endpoint);

        void endpointDeleted(WebhookEndpoint endpoint);

        void audit(String actor, String action, String resourceType, String resourceId, UUID merchantId, Map<String, String> details);
    }
}
