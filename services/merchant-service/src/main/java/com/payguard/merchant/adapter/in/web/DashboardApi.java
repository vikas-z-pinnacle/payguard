package com.payguard.merchant.adapter.in.web;

import static com.payguard.merchant.adapter.in.web.Dtos.allowOnly;
import static com.payguard.merchant.adapter.in.web.Dtos.instant;
import static com.payguard.merchant.adapter.in.web.Dtos.integer;
import static com.payguard.merchant.adapter.in.web.Dtos.strings;
import static com.payguard.merchant.adapter.in.web.Dtos.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.payguard.common.web.Caller;
import com.payguard.merchant.adapter.in.web.Dtos.ApiKeyDto;
import com.payguard.merchant.adapter.in.web.Dtos.BankAccountDto;
import com.payguard.merchant.adapter.in.web.Dtos.CreatedApiKey;
import com.payguard.merchant.adapter.in.web.Dtos.CreatedWebhookEndpoint;
import com.payguard.merchant.adapter.in.web.Dtos.MerchantSettings;
import com.payguard.merchant.adapter.in.web.Dtos.RotatedSecret;
import com.payguard.merchant.adapter.in.web.Dtos.WebhookEndpointDto;
import com.payguard.merchant.application.CredentialService;
import com.payguard.merchant.application.MerchantService;
import com.payguard.merchant.application.MerchantService.FraudPolicyPatch;
import com.payguard.merchant.domain.Access;
import com.payguard.merchant.domain.ApiKeys;
import com.payguard.merchant.domain.MerchantTypes.DomainException;
import com.payguard.merchant.domain.MerchantTypes.Merchant;
import com.payguard.merchant.domain.WebhookEndpoints;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Merchant self-service (dashboard-v1.yaml, Settings and Developers tags), reached through the gateway BFF. */
@RestController
@RequestMapping("/dashboard/v1/merchant")
public class DashboardApi {

    private final MerchantService merchants;
    private final CredentialService credentials;
    private final Clock clock;

    public DashboardApi(MerchantService merchants, CredentialService credentials, Clock clock) {
        this.merchants = merchants;
        this.credentials = credentials;
        this.clock = clock;
    }

    static Access access(Caller caller, String merchantId) {
        return Access.resolve(caller.subject(), caller.merchantId(), caller.roles(), caller.authType(), Dtos.uuid(merchantId, "merchant_id"));
    }

    // ---- settings ------------------------------------------------------------------------

    @GetMapping("/settings")
    public ResponseEntity<MerchantSettings> settings(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId) {
        Merchant m = merchants.get(access(caller, merchantId));
        return ResponseEntity.ok().eTag(Integer.toString(m.version())).body(MerchantSettings.of(m));
    }

    @PatchMapping(path = "/settings", consumes = {"application/merge-patch+json", "application/json"})
    public ResponseEntity<MerchantSettings> updateSettings(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                                           @RequestHeader(name = "If-Match", required = false) String ifMatch,
                                                           @RequestBody JsonNode body) {
        if (ifMatch == null) throw new DomainException("if_match_required", "Send If-Match with the version you read.");
        int version;
        try {
            version = Integer.parseInt(ifMatch.replace("\"", "").replace("W/", "").trim());
        } catch (NumberFormatException e) {
            throw new DomainException("version_mismatch", "If-Match does not match the current version.");
        }
        allowOnly(body, Set.of("display_name", "fraud_policy"));
        FraudPolicyPatch policy = null;
        JsonNode fp = body.get("fraud_policy");
        if (fp != null && !fp.isNull()) {
            allowOnly(fp, Set.of("fallback_mode", "fallback_threshold", "review_score", "decline_score"));
            Long review = integer(fp, "review_score");
            Long decline = integer(fp, "decline_score");
            policy = new FraudPolicyPatch(text(fp, "fallback_mode", false), integer(fp, "fallback_threshold"),
                    review == null ? null : Math.toIntExact(review), decline == null ? null : Math.toIntExact(decline));
        }
        Merchant m = merchants.updateSettings(access(caller, merchantId), version, text(body, "display_name", false), policy);
        return ResponseEntity.ok().eTag(Integer.toString(m.version())).body(MerchantSettings.of(m));
    }

    // ---- API keys ----------------------------------------------------------------------------

    @GetMapping("/api-keys")
    public List<ApiKeyDto> keys(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId) {
        return credentials.keys(access(caller, merchantId)).stream().map(k -> ApiKeyDto.of(k, clock.instant())).toList();
    }

    @PostMapping("/api-keys")
    public ResponseEntity<CreatedApiKey> createKey(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                                   @RequestBody JsonNode body) {
        allowOnly(body, Set.of("mode", "scopes", "description", "expires_at"));
        String mode = text(body, "mode", true);
        ApiKeys.Mode parsed;
        try {
            parsed = ApiKeys.Mode.valueOf(mode);
        } catch (IllegalArgumentException e) {
            throw new DomainException("invalid_mode", "mode must be live or test.");
        }
        ApiKeys.Issued issued = credentials.createKey(access(caller, merchantId), parsed, strings(body, "scopes", true),
                text(body, "description", false), instant(body, "expires_at"));
        ApiKeys.ApiKey k = issued.key();
        return ResponseEntity.status(HttpStatus.CREATED).header("Cache-Control", "no-store").body(new CreatedApiKey(k.id(), k.mode().name(),
                k.scopes(), "active", k.secretHint(), k.description(), k.createdAt(), k.expiresAt(), issued.secret()));
    }

    @PostMapping("/api-keys/{keyId}/revoke")
    public ApiKeyDto revokeKey(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                               @PathVariable String keyId) {
        return ApiKeyDto.of(credentials.revokeKey(access(caller, merchantId), keyId), clock.instant());
    }

    // ---- webhook endpoints -------------------------------------------------------------------

    @GetMapping("/webhook-endpoints")
    public List<WebhookEndpointDto> endpoints(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId) {
        return credentials.endpoints(access(caller, merchantId)).stream().map(WebhookEndpointDto::of).toList();
    }

    @PostMapping("/webhook-endpoints")
    public ResponseEntity<CreatedWebhookEndpoint> createEndpoint(Caller caller,
                                                                 @RequestParam(name = "merchant_id", required = false) String merchantId,
                                                                 @RequestBody JsonNode body) {
        allowOnly(body, Set.of("url", "enabled_events", "description"));
        CredentialService.EndpointWithSecret created = credentials.createEndpoint(access(caller, merchantId), text(body, "url", true),
                strings(body, "enabled_events", true), text(body, "description", false));
        WebhookEndpointDto e = WebhookEndpointDto.of(created.endpoint());
        return ResponseEntity.status(HttpStatus.CREATED).header("Cache-Control", "no-store").body(new CreatedWebhookEndpoint(
                e.endpointId(), e.url(), e.enabledEvents(), e.status(), e.description(), e.createdAt(), created.signingSecret()));
    }

    @PatchMapping(path = "/webhook-endpoints/{endpointId}", consumes = {"application/merge-patch+json", "application/json"})
    public WebhookEndpointDto updateEndpoint(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                             @PathVariable String endpointId, @RequestBody JsonNode body) {
        allowOnly(body, Set.of("url", "enabled_events", "status", "description"));
        String status = text(body, "status", false);
        WebhookEndpoints.Status parsed = null;
        if (status != null) {
            if (!status.equals("enabled") && !status.equals("disabled")) throw new DomainException("invalid_status", "status must be enabled or disabled.");
            parsed = WebhookEndpoints.Status.valueOf(status.toUpperCase(Locale.ROOT));
        }
        return WebhookEndpointDto.of(credentials.updateEndpoint(access(caller, merchantId), endpointId(endpointId), text(body, "url", false),
                strings(body, "enabled_events", false), parsed, text(body, "description", false)));
    }

    @DeleteMapping("/webhook-endpoints/{endpointId}")
    public ResponseEntity<Void> deleteEndpoint(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                               @PathVariable String endpointId) {
        credentials.deleteEndpoint(access(caller, merchantId), endpointId(endpointId));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/webhook-endpoints/{endpointId}/rotate-secret")
    public ResponseEntity<RotatedSecret> rotate(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                                @PathVariable String endpointId, @RequestBody(required = false) JsonNode body) {
        long hours = 24;
        if (body != null && !body.isNull()) {
            allowOnly(body, Set.of("overlap_hours"));
            Long h = integer(body, "overlap_hours");
            if (h != null) hours = h;
        }
        CredentialService.Rotation r = credentials.rotateSecret(access(caller, merchantId), endpointId(endpointId), Duration.ofHours(hours));
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(new RotatedSecret(r.signingSecret(), r.previousSecretExpiresAt()));
    }

    // ---- bank accounts ---------------------------------------------------------------------------

    @GetMapping("/bank-accounts")
    public List<BankAccountDto> bankAccounts(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId) {
        return credentials.bankAccounts(access(caller, merchantId)).stream().map(BankAccountDto::of).toList();
    }

    @PostMapping("/bank-accounts")
    public ResponseEntity<BankAccountDto> addBankAccount(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                                         @RequestBody JsonNode body) {
        allowOnly(body, Set.of("country", "currency", "holder_name", "account_number", "routing_code"));
        return ResponseEntity.status(HttpStatus.CREATED).body(BankAccountDto.of(credentials.addBankAccount(access(caller, merchantId),
                text(body, "country", true), text(body, "currency", true), text(body, "holder_name", true),
                text(body, "account_number", true), text(body, "routing_code", true))));
    }

    private static UUID endpointId(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new DomainException("endpoint_not_found", "No such webhook endpoint.");
        }
    }
}
