package com.payguard.merchant.adapter.in.web;

import static com.payguard.merchant.adapter.in.web.Dtos.allowOnly;
import static com.payguard.merchant.adapter.in.web.Dtos.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.payguard.common.web.Caller;
import com.payguard.merchant.adapter.in.web.Dtos.BankAccountDto;
import com.payguard.merchant.adapter.in.web.Dtos.MerchantSettings;
import com.payguard.merchant.application.CredentialService;
import com.payguard.merchant.application.MerchantService;
import com.payguard.merchant.domain.Access;
import com.payguard.merchant.domain.MerchantTypes.DomainException;
import com.payguard.merchant.domain.MerchantTypes.Status;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Platform administration (PLATFORM_ADMIN only; every action audited). */
@RestController
@RequestMapping("/dashboard/v1/admin/merchants")
public class AdminApi {

    private final MerchantService merchants;
    private final CredentialService credentials;

    public AdminApi(MerchantService merchants, CredentialService credentials) {
        this.merchants = merchants;
        this.credentials = credentials;
    }

    @PostMapping
    public ResponseEntity<MerchantSettings> create(Caller caller, @RequestBody JsonNode body) {
        allowOnly(body, Set.of("legal_name", "display_name", "country", "default_currency", "mcc", "website", "admin_subject"));
        // Creating a merchant targets no existing tenant; the access check is the PLATFORM_ADMIN role.
        Access access = Access.resolve(caller.subject(), caller.merchantId(), caller.roles(), caller.authType(), new UUID(0, 0));
        return ResponseEntity.status(HttpStatus.CREATED).body(MerchantSettings.of(merchants.create(access, new MerchantService.NewMerchant(
                text(body, "legal_name", true), text(body, "display_name", true), text(body, "country", true),
                text(body, "default_currency", true), text(body, "mcc", true), text(body, "website", false),
                text(body, "admin_subject", true)))));
    }

    @PostMapping("/{merchantId}/status")
    public MerchantSettings status(Caller caller, @PathVariable String merchantId, @RequestBody JsonNode body) {
        allowOnly(body, Set.of("status", "reason"));
        Status status;
        try {
            status = Status.valueOf(text(body, "status", true).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new DomainException("invalid_status", "status must be active, suspended, frozen or closed.");
        }
        return MerchantSettings.of(merchants.changeStatus(DashboardApi.access(caller, merchantId), status, text(body, "reason", true)));
    }

    @PostMapping("/{merchantId}/bank-accounts/{bankAccountId}/verify")
    public BankAccountDto verify(Caller caller, @PathVariable String merchantId, @PathVariable String bankAccountId) {
        return BankAccountDto.of(credentials.verifyBankAccount(DashboardApi.access(caller, merchantId),
                Dtos.uuid(bankAccountId, "bank_account_id")));
    }
}
