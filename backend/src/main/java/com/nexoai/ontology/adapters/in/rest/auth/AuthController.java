package com.nexoai.ontology.adapters.in.rest.auth;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.identity.AuthService;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.security.SecurityProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Login and session. The access token is returned in the body and kept in memory by the client;
 * the refresh token only travels in an HttpOnly cookie. See docs/adr/0002-authentication.md.
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    static final String REFRESH_COOKIE = "nexo_refresh";

    private final AuthService auth;
    private final SecurityProperties properties;

    public record LoginRequest(@NotBlank @Size(max = 63) String tenant, @NotBlank @Size(max = 255) String email,
                               @NotBlank @Size(max = 200) String password) {}

    public record RegisterRequest(@NotBlank String tenant, @NotBlank @Size(max = 255) String tenantName,
                                  @NotBlank @Email @Size(max = 255) String email, @NotBlank String password) {}

    public record TokenPasswordRequest(@NotBlank String token, @NotBlank String password) {}

    public record UserInfo(UUID id, String email, Role role, List<String> permissions) {}

    public record TenantInfo(UUID id, String slug, String name, String plan) {}

    public record SessionResponse(String accessToken, String tokenType, long expiresIn,
                                  UserInfo user, TenantInfo tenant) {}

    @PostMapping("/login")
    public ResponseEntity<SessionResponse> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
        return respond(auth.login(body.tenant(), body.email(), body.password(), request.getRemoteAddr()));
    }

    /** The custom header cannot be sent cross-site without a CORS preflight, which protects the cookie. */
    @PostMapping("/refresh")
    public ResponseEntity<SessionResponse> refresh(
            @CookieValue(name = REFRESH_COOKIE, required = false) String refreshToken,
            @RequestHeader(name = "X-Requested-With", required = false) String requestedWith) {
        requireSameSite(requestedWith);
        if (refreshToken == null) throw new OntologyException(ErrorCode.UNAUTHENTICATED, "No session");
        return respond(auth.refresh(refreshToken));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@CookieValue(name = REFRESH_COOKIE, required = false) String refreshToken,
                                       @RequestHeader(name = "X-Requested-With", required = false) String requestedWith) {
        requireSameSite(requestedWith);
        if (refreshToken != null) auth.logout(refreshToken);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO)).build();
    }

    public record LoginConfig(boolean registrationEnabled) {}

    @GetMapping("/config")
    public LoginConfig config() {
        return new LoginConfig(auth.registrationEnabled());
    }

    @PostMapping("/register")
    public ResponseEntity<SessionResponse> register(@Valid @RequestBody RegisterRequest body) {
        return respond(auth.register(body.tenant(), body.tenantName(), body.email(), body.password()));
    }

    @PostMapping("/accept-invitation")
    public ResponseEntity<SessionResponse> acceptInvitation(@Valid @RequestBody TokenPasswordRequest body) {
        return respond(auth.acceptInvitation(body.token(), body.password()));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<Void> resetPassword(@Valid @RequestBody TokenPasswordRequest body) {
        auth.resetPassword(body.token(), body.password());
        return ResponseEntity.noContent().build();
    }

    private static void requireSameSite(String requestedWith) {
        if (requestedWith == null) {
            throw new OntologyException(ErrorCode.INVALID_REQUEST, "The header X-Requested-With is required");
        }
    }

    private ResponseEntity<SessionResponse> respond(AuthService.Session session) {
        var user = session.user();
        var tenant = session.tenant();
        SessionResponse body = new SessionResponse(session.accessToken(), "Bearer", session.expiresInSeconds(),
                new UserInfo(user.id(), user.email(), user.role(),
                        user.role().permissions().stream().map(Permission::value).sorted().toList()),
                new TenantInfo(tenant.id(), tenant.slug(), tenant.name(), tenant.plan()));
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE,
                        cookie(session.refreshToken(), properties.jwt().refreshTokenLifetime()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(body);
    }

    private String cookie(String value, Duration maxAge) {
        return ResponseCookie.from(REFRESH_COOKIE, value)
                .httpOnly(true).secure(properties.cookie().secure()).sameSite("Strict")
                .path("/api/auth").maxAge(maxAge).build().toString();
    }
}
