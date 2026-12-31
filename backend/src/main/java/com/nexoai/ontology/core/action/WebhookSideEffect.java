package com.nexoai.ontology.core.action;

import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.net.OutboundPolicy;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Posts the executed action to a URL. */
@Component
@RequiredArgsConstructor
class WebhookSideEffect implements SideEffect {

    private final OutboundHttp http;
    private final FieldVault vault;
    private final OutboundPolicy policy;
    private final ObjectMapper mapper;

    @Override
    public String type() {
        return "WEBHOOK";
    }

    @Override
    public void validate(JsonNode config) {
        policy.check(URI.create(url(config)).getHost());
    }

    @Override
    public void execute(JsonNode config, ActionType type, ActionRecord record) {
        // The id lets the receiver recognise a delivery that was repeated
        http.postJson(url(config), Map.of("X-Nexo-Delivery", record.id().toString()),
                mapper.writeValueAsString(payload(type, record)), Duration.ofSeconds(10)).orFail("The webhook");
    }

    protected String url(JsonNode config) {
        return config.path("url").asString("");
    }

    protected Map<String, Object> payload(ActionType type, ActionRecord record) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("actionType", type.name());
        payload.put("objectType", type.targetType());
        payload.put("objectId", record.objectId());
        payload.put("performedBy", record.performedBy());
        payload.put("timestamp", record.performedAt());
        // Whom the object is about stays here
        payload.put("data", vault.sealer(type.targetTypeId()).anonymous(record.afterState()));
        return payload;
    }
}
