package com.payguard.gateway.bff;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.security.web.util.UrlUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Ends the IdP session too (OIDC RP-initiated logout), not just the gateway session. Without this,
 * the SPA's next 401 → login redirect finds Keycloak's SSO session still alive and signs the user
 * straight back in, so "Sign out" appears to do nothing.
 * <p>
 * The SPA calls {@code POST /logout} with fetch, so a 302 to the IdP cannot be followed (cross-origin).
 * Instead the response is {@code 200 {"logout_url": "..."}} and the SPA navigates there; Keycloak then
 * returns the browser to {@code post_logout_redirect_uri}. When no end-session endpoint is known (or
 * there was no OIDC session), the response stays {@code 204}.
 */
final class OidcLogoutResponder implements LogoutSuccessHandler {

    private final ClientRegistrationRepository clients;
    private final String configuredEndSessionUri;
    private final ObjectMapper json = new ObjectMapper();

    OidcLogoutResponder(ClientRegistrationRepository clients, String configuredEndSessionUri) {
        this.clients = clients;
        this.configuredEndSessionUri = configuredEndSessionUri;
    }

    @Override
    public void onLogoutSuccess(HttpServletRequest request, HttpServletResponse response, Authentication auth) throws IOException {
        String url = logoutUrl(request, auth);
        if (url == null) {
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setHeader("Cache-Control", "no-store");
        json.writeValue(response.getOutputStream(), Map.of("logout_url", url));
    }

    private String logoutUrl(HttpServletRequest request, Authentication auth) {
        if (!(auth instanceof OAuth2AuthenticationToken token) || !(token.getPrincipal() instanceof OidcUser user)) return null;
        ClientRegistration registration = clients.findByRegistrationId(token.getAuthorizedClientRegistrationId());
        if (registration == null) return null;
        String endSession = StringUtils.hasText(configuredEndSessionUri) ? configuredEndSessionUri
                : (String) registration.getProviderDetails().getConfigurationMetadata().get("end_session_endpoint");
        if (!StringUtils.hasText(endSession)) return null;

        // Back to the dashboard root on the origin the browser used (forwarded headers are honoured).
        String postLogout = UriComponentsBuilder.fromUriString(UrlUtils.buildFullRequestUrl(request))
                .replacePath(request.getContextPath() + "/").replaceQuery(null).fragment(null).build().toUriString();
        return UriComponentsBuilder.fromUriString(endSession)
                .queryParam("id_token_hint", user.getIdToken().getTokenValue())
                .queryParam("client_id", registration.getClientId())
                .queryParam("post_logout_redirect_uri", postLogout)
                .encode().build().toUriString();
    }
}
