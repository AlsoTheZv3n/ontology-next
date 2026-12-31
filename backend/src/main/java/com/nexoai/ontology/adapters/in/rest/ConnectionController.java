package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.security.SecurityProperties;
import com.nexoai.ontology.core.connector.oauth.OAuthConnections;
import com.nexoai.ontology.core.connector.oauth.OAuthProviders;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Accounts at other services that this workspace connected. */
@RestController
@RequestMapping("/api/v1/connections")
@RequiredArgsConstructor
public class ConnectionController {

    static final String COOKIE = "nexo_oauth";

    public record Service(String id, String displayName) {}

    /** @param connectionId to renew the consent of a connection */
    public record AuthorizeRequest(@NotBlank String service, UUID connectionId) {}

    public record ConsentPage(String url) {}

    private final OAuthConnections connections;
    private final OAuthProviders providers;
    private final SecurityProperties properties;

    @GetMapping
    @PreAuthorize("hasAuthority('connectors:read')")
    public List<OAuthConnections.Connection> list() {
        return connections.all();
    }

    @GetMapping("/services")
    @PreAuthorize("hasAuthority('connectors:read')")
    public List<Service> services() {
        return providers.all().stream().map(p -> new Service(p.id(), p.displayName())).toList();
    }

    /** Returns the address of the page where the person gives the consent. It ends at {@link OAuthCallbackController}. */
    @PostMapping("/authorize")
    @PreAuthorize("hasAuthority('connectors:manage')")
    public ResponseEntity<ConsentPage> authorize(@Valid @RequestBody AuthorizeRequest r) {
        OAuthConnections.Authorization authorization = connections.authorize(r.service(), r.connectionId());
        // Lax, because the browser comes back from another site
        ResponseCookie cookie = ResponseCookie.from(COOKIE, authorization.browserSecret()).httpOnly(true).secure(properties.cookie().secure())
                .sameSite("Lax").path(OAuthConnections.CALLBACK).maxAge(OAuthConnections.CONSENT_LIFETIME).build();
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(new ConsentPage(authorization.url()));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('connectors:manage')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        connections.delete(id);
    }
}
