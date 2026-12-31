package com.nexoai.ontology.core.connector.oauth;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * A service that this platform is registered with.
 *
 * @param clientSecret   null in everything that leaves {@link OAuthProviders}
 * @param apiOrigins     servers that may receive a token, such as {@code https://api.example.com}
 * @param authParameters added to the address of the consent page, such as {@code access_type=offline}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OAuthProvider(String id, String displayName, String clientId, String clientSecret, String authUrl, String tokenUrl,
                            String scopes, List<String> apiOrigins, boolean pkce, Map<String, String> authParameters) {

    OAuthProvider withSecret(String secret) {
        return new OAuthProvider(id, displayName, clientId, secret, authUrl, tokenUrl, scopes, apiOrigins, pkce, authParameters);
    }

    @Override
    public String toString() {
        return "OAuthProvider[" + id + "]";
    }
}
