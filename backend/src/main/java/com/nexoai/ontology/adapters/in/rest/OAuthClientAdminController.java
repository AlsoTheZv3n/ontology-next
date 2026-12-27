package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.connector.oauth.OAuthProvider;
import com.nexoai.ontology.core.connector.oauth.OAuthProviders;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Applications that the operator registered at other services. The secret goes in and never comes out. */
@RestController
@RequestMapping("/api/admin/oauth-clients")
@RequiredArgsConstructor
public class OAuthClientAdminController {

    /** For a known service, clientId and clientSecret are enough. What is left out stays as it is. */
    public record Registration(String displayName, String clientId, String clientSecret, String authUrl, String tokenUrl, String scopes,
                               List<String> apiOrigins, Boolean pkce, Map<String, String> authParameters) {
        @Override
        public String toString() {
            return "Registration[" + clientId + "]";
        }
    }

    private final OAuthProviders providers;

    @GetMapping
    @PreAuthorize("hasAuthority('platform:admin')")
    public List<OAuthProvider> list() {
        return providers.all();
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('platform:admin')")
    public OAuthProvider save(@PathVariable @Pattern(regexp = "[a-z0-9-]{1,100}") String id, @Valid @RequestBody Registration r) {
        return providers.save(new OAuthProvider(id, r.displayName(), r.clientId(), r.clientSecret(), r.authUrl(), r.tokenUrl(), r.scopes(),
                r.apiOrigins(), r.pkce() == null || r.pkce(), r.authParameters()));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('platform:admin')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        providers.delete(id);
    }
}
