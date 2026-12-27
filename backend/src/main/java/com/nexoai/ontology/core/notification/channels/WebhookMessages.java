package com.nexoai.ontology.core.notification.channels;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.net.OutboundHttp;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.Map;

/** Posts to the webhook address of a room. The address itself is a secret, so it never appears in an error. */
final class WebhookMessages {

    private WebhookMessages() {}

    static void post(OutboundHttp http, ObjectMapper mapper, ObjectNode config, Object payload, String service) {
        OutboundHttp.Response response = http.postJson(config.path("webhookUrl").asString(""), Map.of(),
                mapper.writeValueAsString(payload), Duration.ofSeconds(10));
        if (!response.ok()) throw new OntologyException(ErrorCode.UPSTREAM_FAILED, service + " answered with HTTP " + response.status());
    }
}
