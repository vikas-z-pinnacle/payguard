package com.payguard.gateway.bff;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.common.web.RequestIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Two filter chains (ADR-0013 §2-3):
 * <ol>
 *   <li>Merchant API ({@code /v1/**}) and probes: stateless, no session, no CSRF. Requests are
 *       authenticated by HMAC in the gateway controller.</li>
 *   <li>Dashboard BFF: OIDC authorization-code login (PKCE handled by Spring Security), the session
 *       in Redis behind an HttpOnly SameSite=Strict cookie, double-submit CSRF on state-changing
 *       requests ({@code PG_CSRF} cookie → {@code X-CSRF-Token} header). Tokens never reach the browser.</li>
 * </ol>
 */
@Configuration
public class SecurityConfig {

    private final ObjectMapper json = new ObjectMapper();

    @Bean
    @Order(1)
    SecurityFilterChain merchantApi(HttpSecurity http) throws Exception {
        http.securityMatcher("/v1/**", "/actuator/**")
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .securityContext(c -> c.disable());
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain dashboard(HttpSecurity http, ClientRegistrationRepository clients,
                                  @Value("${server.servlet.session.cookie.secure:true}") boolean secureCookies,
                                  @Value("${payguard.gateway.post-login-redirect:/}") String postLogin,
                                  @Value("${payguard.gateway.oidc-end-session-uri:}") String endSessionUri) throws Exception {
        // PKCE for the confidential client too (Spring applies it only to public clients by default; ADR-0013 §3).
        DefaultOAuth2AuthorizationRequestResolver authorizationRequests =
                new DefaultOAuth2AuthorizationRequestResolver(clients, "/oauth2/authorization");
        authorizationRequests.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());

        CookieCsrfTokenRepository csrfRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepository.setCookieName("PG_CSRF");
        csrfRepository.setHeaderName("X-CSRF-Token");
        csrfRepository.setCookieCustomizer(c -> c.sameSite("Strict").secure(secureCookies).path("/"));
        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler(); // plain (non-XOR) value for an SPA

        http.authorizeHttpRequests(a -> a
                        .requestMatchers(r -> r.getRequestURI().startsWith("/dashboard/")).authenticated()
                        .anyRequest().permitAll())
                .oauth2Login(o -> o.authorizationEndpoint(a -> a.authorizationRequestResolver(authorizationRequests))
                        .defaultSuccessUrl(postLogin, true))
                .csrf(c -> c.csrfTokenRepository(csrfRepository).csrfTokenRequestHandler(csrfHandler))
                .addFilterAfter(new CsrfCookieFilter(), BasicAuthenticationFilter.class)
                .exceptionHandling(e -> e
                        // API calls from the SPA get problem JSON, not a login redirect.
                        .defaultAuthenticationEntryPointFor((req, res, ex) -> problem(res, req, 401, "unauthorized", "Sign in to continue."),
                                r -> r.getRequestURI().startsWith("/dashboard/v1/"))
                        .accessDeniedHandler((req, res, ex) -> problem(res, req, 403, "csrf_or_access_denied",
                                "Missing or invalid X-CSRF-Token, or access denied.")))
                .logout(l -> l.logoutUrl("/logout").deleteCookies("PG_SESSION", "PG_CSRF")
                        .logoutSuccessHandler(new OidcLogoutResponder(clients, endSessionUri)));
        return http.build();
    }

    private void problem(HttpServletResponse response, HttpServletRequest request, int status, String code, String detail) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "https://docs.payguard.example/errors/" + code);
        body.put("title", status == 401 ? "Unauthorized" : "Forbidden");
        body.put("status", status);
        body.put("detail", detail);
        body.put("instance", request.getRequestURI());
        body.put("code", code);
        body.put("request_id", MDC.get(RequestIdFilter.MDC_KEY));
        body.put("retryable", false);
        response.setStatus(status);
        response.setContentType("application/problem+json");
        json.writeValue(response.getOutputStream(), body);
    }

    /** Spring Security 6 loads CSRF tokens lazily; touching it makes the PG_CSRF cookie appear for the SPA. */
    static final class CsrfCookieFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
            if (token != null) token.getToken();
            chain.doFilter(request, response);
        }
    }
}
