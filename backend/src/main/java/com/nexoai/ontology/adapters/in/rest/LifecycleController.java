package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.adapters.in.graphql.ObjectView;
import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.schema.Lifecycle;
import com.nexoai.ontology.core.schema.LifecycleService;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.UUID;

/** States of objects, see docs/lifecycle.md. */
@RestController
@RequiredArgsConstructor
public class LifecycleController {

    /** @param property holds the state; null if the type has no lifecycle */
    public record State(String property, String state, List<Lifecycle.Transition> transitions) {}

    /** @param expectedVersion the version that the person saw; may be left out */
    public record Move(@NotBlank String to, Long expectedVersion) {}

    private final LifecycleService lifecycles;
    private final SchemaCatalog schema;
    private final ObjectReader reader;
    private final ObjectStore objects;
    private final ObjectWriter writer;

    @GetMapping("/api/v1/ontology/object-types/{id}/lifecycle")
    @PreAuthorize("hasAuthority('schema:read')")
    public ResponseEntity<Lifecycle> get(@PathVariable UUID id) {
        Lifecycle lifecycle = schema.type(id).lifecycle();
        return lifecycle == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(lifecycle);
    }

    @PutMapping("/api/v1/ontology/object-types/{id}/lifecycle")
    @PreAuthorize("hasAuthority('schema:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void set(@PathVariable UUID id, @RequestBody Lifecycle lifecycle) {
        lifecycles.set(id, lifecycle);
    }

    @DeleteMapping("/api/v1/ontology/object-types/{id}/lifecycle")
    @PreAuthorize("hasAuthority('schema:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable UUID id) {
        lifecycles.set(id, null);
    }

    /** The state of an object and where it can go from there. */
    @GetMapping("/api/v1/objects/{id}/transitions")
    @PreAuthorize("hasAuthority('objects:read')")
    public State state(@PathVariable UUID id) {
        OntologyObject object = reader.get(id);
        Lifecycle lifecycle = schema.type(object.getObjectTypeId()).lifecycle();
        if (lifecycle == null) return new State(null, null, List.of());
        String state = object.getProperties().path(lifecycle.property()).asString(null);
        return new State(lifecycle.property(), state, lifecycle.from(state));
    }

    @PostMapping("/api/v1/objects/{id}/transitions")
    @PreAuthorize("hasAuthority('objects:write')")
    public ObjectView move(@PathVariable UUID id, @Valid @RequestBody Move body) {
        Lifecycle lifecycle = schema.type(objects.get(id).getObjectTypeId()).lifecycle();
        if (lifecycle == null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Objects of this type have no lifecycle");
        reader.requireWrite(null, id, List.of(lifecycle.property()));
        return ObjectView.of(reader.shown("change", writer.update(id, JsonNodeFactory.instance.objectNode().put(lifecycle.property(), body.to()), body.expectedVersion(), ChangeSource.USER)));
    }
}
