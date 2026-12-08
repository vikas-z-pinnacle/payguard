package com.payguard.merchant.application;

import com.payguard.common.db.UuidV7;
import com.payguard.merchant.application.MerchantPorts.MerchantEvents;
import com.payguard.merchant.application.MerchantPorts.MerchantStore;
import com.payguard.merchant.application.MerchantPorts.Membership;
import com.payguard.merchant.domain.Access;
import com.payguard.merchant.domain.Access.Permission;
import com.payguard.merchant.domain.MerchantTypes.DomainException;
import com.payguard.merchant.domain.MerchantTypes.FallbackMode;
import com.payguard.merchant.domain.MerchantTypes.FraudPolicy;
import com.payguard.merchant.domain.MerchantTypes.Merchant;
import com.payguard.merchant.domain.MerchantTypes.Role;
import com.payguard.merchant.domain.MerchantTypes.Status;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.transaction.support.TransactionTemplate;

/** Merchant lifecycle and settings. Every change publishes MerchantState (compacted topic) and an audit event. */
public class MerchantService {

    /** Revoked keys stay in MerchantState this long so every gateway drops them even after a restart. */
    static final Duration REVOCATION_WINDOW = Duration.ofHours(24);

    private final MerchantStore store;
    private final MerchantEvents events;
    private final TransactionTemplate tx;
    private final Clock clock;

    public MerchantService(MerchantStore store, MerchantEvents events, TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    public record NewMerchant(String legalName, String displayName, String country, String defaultCurrency, String mcc,
                              String website, String adminSubject) {}

    /** Ops onboarding: the merchant plus its first MERCHANT_ADMIN member. */
    public Merchant create(Access access, NewMerchant n) {
        access.require(Permission.PLATFORM_ADMIN);
        if (n.adminSubject() == null || n.adminSubject().isBlank()) throw new DomainException("invalid_admin_subject", "admin_subject is required.");
        Merchant m = Merchant.create(UuidV7.generate(clock), n.legalName(), n.displayName(), n.country(), n.defaultCurrency(),
                n.mcc(), n.website(), clock.instant());
        return tx.execute(s -> {
            store.bindMerchant(m.id());
            store.insertMerchant(m);
            store.addMember(m.id(), n.adminSubject(), Role.MERCHANT_ADMIN.name(), access.actor());
            events.merchantState(m, List.of());
            events.audit(access.actor(), "merchant.created", "merchant", m.id().toString(), m.id(), Map.of("admin_subject", n.adminSubject()));
            return m;
        });
    }

    public Merchant get(Access access) {
        access.require(Permission.READ_SETTINGS);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            return store.findMerchant(access.merchantId()).orElseThrow(MerchantService::notFound);
        });
    }

    /**
     * Merge-patch of display name and fraud policy with optimistic locking: {@code ifMatch} is the
     * version the client read (contract: 412 if it changed).
     */
    public Merchant updateSettings(Access access, int ifMatch, String displayName, FraudPolicyPatch policyPatch) {
        access.require(Permission.WRITE_SETTINGS);
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            Merchant current = store.findMerchant(access.merchantId()).orElseThrow(MerchantService::notFound);
            if (current.version() != ifMatch) throw new DomainException("version_mismatch", "Settings changed since you read them; reload and retry.");
            FraudPolicy policy = policyPatch == null ? current.fraudPolicy() : policyPatch.applyTo(current.fraudPolicy());
            Merchant updated = current.withSettings(displayName == null ? current.displayName() : displayName, policy, clock.instant());
            if (!store.updateMerchant(updated, ifMatch)) throw new DomainException("version_mismatch", "Settings changed since you read them; reload and retry.");
            Merchant saved = store.findMerchant(access.merchantId()).orElseThrow();
            events.merchantState(saved, store.keysRevokedSince(saved.id(), clock.instant().minus(REVOCATION_WINDOW)));
            events.audit(access.actor(), "merchant.settings_updated", "merchant", saved.id().toString(), saved.id(),
                    Map.of("version", Integer.toString(saved.version())));
            return saved;
        });
    }

    /** Ops: suspend, freeze, reactivate or close. Payment and ledger services react to the MerchantState event. */
    public Merchant changeStatus(Access access, Status status, String reason) {
        access.require(Permission.PLATFORM_ADMIN);
        if (reason == null || reason.length() < 5) throw new DomainException("reason_required", "A reason (5+ characters) is required.");
        return tx.execute(s -> {
            store.bindMerchant(access.merchantId());
            Merchant current = store.findMerchant(access.merchantId()).orElseThrow(MerchantService::notFound);
            Merchant updated = current.withStatus(status, clock.instant());
            if (updated == current) return current;
            if (!store.updateMerchant(updated, current.version())) throw new DomainException("version_mismatch", "Concurrent change; retry.");
            Merchant saved = store.findMerchant(access.merchantId()).orElseThrow();
            events.merchantState(saved, store.keysRevokedSince(saved.id(), clock.instant().minus(REVOCATION_WINDOW)));
            events.audit(access.actor(), "merchant.status_changed", "merchant", saved.id().toString(), saved.id(),
                    Map.of("from", current.status().name(), "to", status.name(), "reason", reason));
            return saved;
        });
    }

    public List<Membership> memberships(String subject) {
        return tx.execute(s -> {
            store.bindSystem();
            return store.memberships(subject);
        });
    }

    /** Partial fraud policy (JSON merge-patch): absent fields keep their current value. */
    public record FraudPolicyPatch(String fallbackMode, Long fallbackThreshold, Integer reviewScore, Integer declineScore) {
        FraudPolicy applyTo(FraudPolicy p) {
            return new FraudPolicy(
                    fallbackMode == null ? p.fallbackMode() : parseMode(fallbackMode),
                    fallbackThreshold == null ? p.fallbackThresholdMinor() : fallbackThreshold,
                    reviewScore == null ? p.reviewScore() : reviewScore,
                    declineScore == null ? p.declineScore() : declineScore);
        }

        private static FallbackMode parseMode(String mode) {
            try {
                return FallbackMode.valueOf(mode.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new DomainException("invalid_fraud_policy", "fallback_mode must be threshold, allow_all or decline_all.");
            }
        }
    }

    static DomainException notFound() {
        return new DomainException("merchant_not_found", "No such merchant.");
    }
}
