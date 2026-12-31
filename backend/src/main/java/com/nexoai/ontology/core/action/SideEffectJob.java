package com.nexoai.ontology.core.action;

import com.nexoai.ontology.core.jobs.JobHandler;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

/** Payload: {@code {"recordId": …, "index": position in the side effects of the action type}}. */
@Component
class SideEffectJob implements JobHandler {

    static final String TYPE = "SIDE_EFFECT";

    private final ActionStore store;
    private final List<SideEffect> sideEffects;

    SideEffectJob(ActionStore store, List<SideEffect> sideEffects) {
        this.store = store;
        this.sideEffects = sideEffects;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void handle(JsonNode payload) {
        ActionRecord record = store.record(UUID.fromString(payload.path("recordId").asString()));
        ActionType type = store.type(record.actionTypeId());
        int index = payload.path("index").asInt();
        if (index >= type.sideEffects().size()) return;   // the action type was changed since
        ActionType.SideEffectConfig config = type.sideEffects().get(index);
        find(config.type()).execute(config.config(), type, record);
    }

    SideEffect find(String type) {
        return sideEffects.stream().filter(s -> s.type().equals(type)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown side effect " + type));
    }
}
