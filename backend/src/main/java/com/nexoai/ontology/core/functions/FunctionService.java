package com.nexoai.ontology.core.functions;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.expression.Expression;
import com.nexoai.ontology.core.expression.ExpressionException;
import com.nexoai.ontology.core.functions.FunctionLog.Use;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** Formulas under a name, for computed properties and steps of workflows. See docs/functions.md. */
@Service
@RequiredArgsConstructor
public class FunctionService {

    public record Function(String name, String description, List<String> parameters, String expression, String updatedBy, Instant updatedAt) {}

    /** @param value null in JSON if the formula gives none */
    public record Result(JsonNode value, long micros) {}

    private static final String NAME = "[a-zA-Z][A-Za-z0-9_]{0,49}";
    private static final int MAX_PARAMETERS = 10;

    private final FunctionStore store;
    private final ComputedProperties properties;
    private final FunctionLog log;
    private final AuditEventService audit;
    private final Clock clock;

    @Transactional(readOnly = true)
    public List<Function> all() {
        return store.all();
    }

    @Transactional(readOnly = true)
    public Function get(String name) {
        return store.find(name).orElseThrow(() -> OntologyException.notFound("Function", name));
    }

    /** Creates or replaces a function. What uses it is calculated again. */
    @Transactional
    public Function save(String name, String description, List<String> parameters, String expression) {
        List<String> names = parameters == null ? List.of() : parameters;
        if (!name.matches(NAME)) throw invalid("The name of a function has up to 50 letters, digits and _, and starts with a letter");
        if (Expression.isBuiltIn(name) || List.of("true", "false", "null").contains(name)) throw invalid(name + " exists already in the language");
        if (names.size() > MAX_PARAMETERS || !names.stream().allMatch(p -> p != null && p.matches(NAME)) || new HashSet<>(names).size() != names.size()) {
            throw invalid("A function has up to " + MAX_PARAMETERS + " parameters with different names of letters, digits and _");
        }
        for (String field : Expression.parse(expression).fields()) {
            if (!names.contains(field)) throw invalid((field.equals(Expression.WHOLE_DOCUMENT) ? "A function reads its parameters by their names" : field + " is no parameter of the function"));
        }
        boolean changed = store.find(name).filter(f -> f.parameters().equals(names) && f.expression().equals(expression)).isEmpty();
        store.save(name, description, names, expression, TenantContext.getCurrentUser(), clock.instant());
        if (changed) {
            properties.functionChanged(name);
            audit.record("CONFIG", "FUNCTION_CHANGED", "function", null, Map.of("name", name, "expression", expression));
        }
        return get(name);
    }

    @Transactional
    public void delete(String name) {
        get(name);
        List<String> users = new ArrayList<>(properties.using(name));
        store.workflows(name).forEach(w -> users.add("the workflow " + w));
        if (!users.isEmpty()) throw new OntologyException(ErrorCode.CONFLICT, name + " is used by " + String.join(", ", users));
        store.delete(name);
        audit.record("CONFIG", "FUNCTION_DELETED", "function", null, Map.of("name", name));
    }

    /** Checks that a function can be called with these arguments. */
    @Transactional(readOnly = true)
    public void requireCallable(String name, JsonNode input) {
        List<String> parameters = get(name).parameters();
        if (!input.isObject() || !input.propertyNames().stream().allMatch(parameters::contains)) throw invalid(name + " takes the parameters " + String.join(", ", parameters));
    }

    /** Calls a function for a step of a workflow. A parameter that is not given is null. */
    public JsonNode call(String name, JsonNode input, UUID runId) {
        Expression expression = Expression.parse(get(name).expression());
        return logged(name, Use.WORKFLOW, runId, () -> expression.evaluate(input)).value();
    }

    /** Tries out a formula that is not saved. */
    public Result evaluate(String expression, JsonNode input) {
        Expression parsed = Expression.parse(expression, store.custom());
        ObjectNode document = input instanceof ObjectNode given ? given : JsonNodeFactory.instance.objectNode();
        return logged("test", Use.TEST, null, () -> parsed.evaluate(document));
    }

    private Result logged(String name, Use use, UUID runId, Supplier<JsonNode> work) {
        long start = System.nanoTime();
        String error = null;
        try {
            JsonNode value = work.get();
            return new Result(value, (System.nanoTime() - start) / 1000);
        } catch (ExpressionException e) {
            error = e.getMessage();
            throw e;
        } finally {
            log.record(name, use, runId, System.nanoTime() - start, error);
        }
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
