package com.nexoai.ontology.core.workflow;

import com.nexoai.ontology.core.crypto.SecretFields;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Encrypts headers and webhook addresses in steps. Steps are recognised by their name when a workflow changes. */
@Component
@RequiredArgsConstructor
class WorkflowSecrets {

    private static final List<String> SECRETS = List.of("headers.*", "webhookUrl");

    private final SecretFields fields;

    ArrayNode sealed(ArrayNode changed, ArrayNode stored) {
        Map<String, ObjectNode> before = new HashMap<>();
        Program.mapped(stored, step -> before.put(step.path("name").asString(""), step));
        return Program.mapped(changed, step -> {
            ObjectNode old = before.getOrDefault(step.path("name").asString(""), JsonNodeFactory.instance.objectNode());
            if (!old.path("headers").isEmpty() && !Objects.equals(host(step), host(old)) && fields.keepsSecret(step, old, SECRETS)) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Step " + step.path("name").asString("")
                        + ": the address changed. Enter the headers again.");
            }
            replace(step, fields.sealChanged(step, old, SECRETS));
        });
    }

    ArrayNode masked(ArrayNode steps) {
        return Program.mapped(steps, step -> replace(step, fields.mask(step, SECRETS)));
    }

    ArrayNode resealed(ArrayNode steps) {
        return Program.mapped(steps, step -> replace(step, fields.reseal(step, SECRETS)));
    }

    ObjectNode opened(ObjectNode step) {
        return fields.open(step, SECRETS);
    }

    private static void replace(ObjectNode step, ObjectNode by) {
        step.removeAll();
        step.setAll(by);
    }

    private static String host(ObjectNode step) {
        String url = step.path("url").asString("");
        try {
            URI uri = URI.create(url);
            return uri.getScheme() + "://" + uri.getHost() + ":" + uri.getPort();
        } catch (IllegalArgumentException e) {
            return url;   // contains a formula
        }
    }
}
