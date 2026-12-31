package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.workflow.Trigger;
import com.nexoai.ontology.core.workflow.Workflow;
import com.nexoai.ontology.core.workflow.WorkflowRun;
import com.nexoai.ontology.core.workflow.WorkflowService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/workflows")
@RequiredArgsConstructor
public class WorkflowController {

    /** @param trigger null for a workflow that is only started by hand */
    public record Definition(@NotBlank @Size(max = 255) String name, @Size(max = 2000) String description, @Valid Trigger trigger,
                             @NotNull ArrayNode steps, Boolean active) {
        boolean switchedOn() {
            return active == null || active;
        }
    }

    private final WorkflowService workflows;
    private final ObjectReader reader;

    @GetMapping
    @PreAuthorize("hasAuthority('workflows:read')")
    public List<Workflow> list() {
        return workflows.all();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('workflows:manage')")
    public Workflow create(@Valid @RequestBody Definition d) {
        return workflows.create(d.name(), d.description(), d.trigger(), d.steps(), d.switchedOn());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('workflows:read')")
    public Workflow get(@PathVariable UUID id) {
        return workflows.get(id);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('workflows:manage')")
    public Workflow update(@PathVariable UUID id, @Valid @RequestBody Definition d) {
        return workflows.update(id, d.name(), d.description(), d.trigger(), d.steps(), d.switchedOn());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('workflows:manage')")
    public void delete(@PathVariable UUID id) {
        workflows.delete(id);
    }

    /** Starts a run. The body becomes {@code trigger} in its formulas. */
    @PostMapping("/{id}/trigger")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('workflows:manage')")
    public WorkflowRun start(@PathVariable UUID id, @RequestBody(required = false) JsonNode data) {
        return workflows.start(id, data);
    }

    @GetMapping("/{id}/runs")
    @PreAuthorize("hasAuthority('workflows:read')")
    public List<WorkflowRun> runs(@PathVariable UUID id, @RequestParam(defaultValue = "50") int limit) {
        return reader.runs(workflows.runs(id, limit));
    }

    @GetMapping("/runs/{runId}")
    @PreAuthorize("hasAuthority('workflows:read')")
    public WorkflowRun run(@PathVariable UUID runId) {
        return reader.runs(List.of(workflows.run(runId))).getFirst();
    }

    @PostMapping("/runs/{runId}/cancel")
    @PreAuthorize("hasAuthority('workflows:manage')")
    public WorkflowRun cancel(@PathVariable UUID runId) {
        return reader.runs(List.of(workflows.cancel(runId))).getFirst();
    }
}
