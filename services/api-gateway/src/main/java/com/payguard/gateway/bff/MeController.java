package com.payguard.gateway.bff;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /dashboard/v1/me} (dashboard-v1.yaml, Session tag): answered by the BFF itself. */
@RestController
public class MeController {

    private final DashboardIdentity identity;

    public MeController(DashboardIdentity identity) {
        this.identity = identity;
    }

    record MerchantDto(UUID merchantId, String displayName, String role) {}

    record Me(String userId, String name, String email, List<String> roles, List<MerchantDto> merchants) {}

    @GetMapping("/dashboard/v1/me")
    public Me me(HttpServletRequest request) {
        DashboardIdentity.User u = identity.user(request);
        Set<String> roles = new LinkedHashSet<>(u.platformRoles());
        List<MerchantDto> merchants = new ArrayList<>();
        for (DashboardIdentity.Membership m : u.memberships()) {
            roles.add(m.role());
            merchants.add(new MerchantDto(m.merchantId(), m.displayName(), m.role()));
        }
        return new Me(u.subject(), u.name() == null ? u.subject() : u.name(), u.email(), List.copyOf(roles), merchants);
    }
}
