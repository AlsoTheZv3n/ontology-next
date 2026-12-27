package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.connector.oauth.OAuthConnections;
import com.nexoai.ontology.core.connector.oauth.OAuthConnections.Outcome;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Where a service sends the browser after the consent. There is no login in this request; the state and the
 * cookie of {@link ConnectionController#authorize} show that it belongs to a consent that was started here.
 */
@RestController
@RequiredArgsConstructor
public class OAuthCallbackController {

    private final OAuthConnections connections;

    @Value("${nexo.public-url}")
    private String publicUrl;

    @GetMapping(OAuthConnections.CALLBACK)
    public ResponseEntity<Void> callback(@RequestParam(required = false) String state, @RequestParam(required = false) String code,
                                         @RequestParam(required = false) String error,
                                         @CookieValue(name = ConnectionController.COOKIE, required = false) String browserSecret) {
        Outcome outcome = connections.finish(state, code, error, browserSecret);
        String target = publicUrl.replaceAll("/+$", "") + "/connectors?" + (outcome.error() == null ? "connected=" + outcome.connectionId() : "connectionError=" + outcome.error());
        // The address of this request contains the code; the next page must not learn it
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, target).header("Referrer-Policy", "no-referrer")
                .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }
}
