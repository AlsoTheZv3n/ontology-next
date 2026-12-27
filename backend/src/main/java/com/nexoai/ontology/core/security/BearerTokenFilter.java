package com.nexoai.ontology.core.security;

import com.nexoai.ontology.core.apikey.ApiKeyService;
import com.nexoai.ontology.core.tenant.TenantContext;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.List;

/**
 * Authenticates {@code Authorization: Bearer …}: an access token, a platform token, an API key or
 * the metrics token. An invalid credential leaves the request anonymous, which ends in a 401.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BearerTokenFilter extends OncePerRequestFilter {

    private final TokenService tokens;
    private final ApiKeyService apiKeys;
    private final SecurityProperties properties;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        try {
            if (header != null && header.startsWith("Bearer ")) {
                authenticate(header.substring(7).trim(), request.getRequestURI());
            }
            chain.doFilter(request, response);
        } finally {
            TenantContext.clear();
            SecurityContextHolder.clearContext();
        }
    }

    private void authenticate(String credential, String path) {
        if (credential.startsWith(ApiKeyService.PREFIX)) {
            apiKeys.authenticate(credential).ifPresent(key -> signIn(
                    new CurrentUser(key.id(), key.tenantId(), "apikey:" + key.name(), CurrentUser.Kind.API_KEY),
                    key.scopes(), "API_KEY"));
        } else if (isMetricsToken(credential) && path.startsWith("/actuator/")) {
            signIn(new CurrentUser(null, null, "metrics", CurrentUser.Kind.PLATFORM),
                    List.of(Permission.METRICS_READ), null);
        } else {
            authenticateToken(credential, path);
        }
    }

    private void authenticateToken(String token, String path) {
        boolean platform = path.startsWith("/api/admin/") || path.startsWith("/actuator/");
        try {
            var verified = tokens.verify(token,
                    platform ? TokenService.Audience.PLATFORM : TokenService.Audience.API);
            if (platform) {
                signIn(new CurrentUser(verified.userId(), null, verified.name(), CurrentUser.Kind.PLATFORM),
                        List.of(Permission.PLATFORM_ADMIN), null);
            } else if (verified.tenantId() != null && verified.role() != null) {
                signIn(new CurrentUser(verified.userId(), verified.tenantId(), verified.name(), CurrentUser.Kind.USER),
                        verified.role().permissions().stream().map(Permission::value).toList(), verified.role().name());
            }
        } catch (JwtException | IllegalArgumentException e) {
            log.debug("Token rejected: {}", e.getMessage());
        }
    }

    private boolean isMetricsToken(String credential) {
        String expected = properties.metricsToken();
        return expected != null && !expected.isEmpty() && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), credential.getBytes(StandardCharsets.UTF_8));
    }

    private static void signIn(CurrentUser user, Collection<String> authorities, String role) {
        if (user.tenantId() != null) TenantContext.set(user.tenantId(), user.name(), role);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                user, null, AuthorityUtils.createAuthorityList(authorities)));
    }
}
