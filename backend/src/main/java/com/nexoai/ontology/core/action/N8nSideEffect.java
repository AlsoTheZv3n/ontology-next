package com.nexoai.ontology.core.action;

import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.net.OutboundPolicy;
import com.nexoai.ontology.core.vault.FieldVault;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/** Starts an n8n workflow and tells it where to report back (with an API key, see README). */
@Component
class N8nSideEffect extends WebhookSideEffect {

    @Value("${nexo.n8n.callback-base-url}")
    private String callbackBaseUrl;

    N8nSideEffect(OutboundHttp http, FieldVault vault, OutboundPolicy policy, ObjectMapper mapper) {
        super(http, vault, policy, mapper);
    }

    @Override
    public String type() {
        return "N8N";
    }

    @Override
    protected String url(JsonNode config) {
        return config.path("webhookUrl").asString("");
    }

    @Override
    protected Map<String, Object> payload(ActionType type, ActionRecord record) {
        Map<String, Object> payload = super.payload(type, record);
        payload.put("triggerSource", "nexo-ontology");
        payload.put("callbackUrl", callbackBaseUrl + "/api/v1/inbound/n8n/callback/" + record.objectId());
        return payload;
    }
}
