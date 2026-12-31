package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.connector.ColumnMapping;
import com.nexoai.ontology.core.connector.ConnectorService;
import com.nexoai.ontology.core.connector.ConnectorService.Inspection;
import com.nexoai.ontology.core.connector.ConnectorService.Settings;
import com.nexoai.ontology.core.connector.ConnectorType;
import com.nexoai.ontology.core.connector.DataSource;
import com.nexoai.ontology.core.connector.DataSourceStore;
import com.nexoai.ontology.core.connector.DataSourceStore.RejectedRecord;
import com.nexoai.ontology.core.connector.LinkMapping;
import com.nexoai.ontology.core.connector.PushService;
import com.nexoai.ontology.core.connector.SyncRun;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Data sources. Secrets in {@code config} come back masked; a masked or missing secret keeps its value in an update. */
@RestController
@RequestMapping("/api/v1/connectors")
@RequiredArgsConstructor
public class ConnectorController {

    /**
     * @param targetObjectType not needed for PUSH and FHIR
     * @param synthetic        the source delivers invented data only; needed for medical data
     */
    public record CreateRequest(
            @NotBlank @Pattern(regexp = "[A-Za-z][A-Za-z0-9_-]{0,99}") String apiName,
            @Size(max = 255) String displayName,
            @NotNull ConnectorType connectorType,
            String targetObjectType,
            ObjectNode config,
            Map<String, @NotNull ColumnMapping> columnMapping,
            List<@NotNull LinkMapping> linkMappings,
            @Size(max = 100) String syncIntervalCron,
            @Size(max = 255) String sourceTable,
            Boolean deleteMissing,
            @Min(0) @Max(10_000) Integer priority,
            @Valid Terms terms,
            Boolean synthetic) {}

    /**
     * @param attribution           text that has to appear next to the data; empty removes it
     * @param expectedIntervalHours after which time without a delivery people are told
     */
    public record Terms(@Size(max = 500) String attribution, @Size(max = 1000) @Pattern(regexp = "|https?://.+") String url,
                        @Min(1) @Max(100_000) Integer expectedIntervalHours) {
        DataSource.Terms value() {
            return new DataSource.Terms(attribution, url, expectedIntervalHours);
        }
    }

    public record UpdateRequest(
            @Size(min = 1, max = 255) String displayName,
            ObjectNode config,
            Map<String, @NotNull ColumnMapping> columnMapping,
            List<@NotNull LinkMapping> linkMappings,
            @Size(max = 100) String syncIntervalCron,
            @Size(max = 255) String sourceTable,
            Boolean deleteMissing,
            @Min(0) @Max(10_000) Integer priority,
            Boolean isActive,
            @Valid Terms terms,
            Boolean synthetic) {}

    public record InspectRequest(@NotNull ConnectorType connectorType, @NotNull ObjectNode config) {}

    public record SyncRequest(boolean full, boolean allowMassDelete) {}

    public record TestResponse(boolean success, String message) {}

    /** @param running whether the source is being loaded right now */
    public record Response(UUID id, String apiName, String displayName, ConnectorType connectorType, String targetObjectType,
                           ObjectNode config, Map<String, ColumnMapping> columnMapping, List<LinkMapping> linkMappings,
                           String syncIntervalCron, String sourceTable, boolean deleteMissing, int priority, boolean isActive,
                           boolean running, int consecutiveFailures, Instant nextRunAt, Instant lastSyncedAt, Instant createdAt,
                           DataSource.Terms terms, Instant overdueSince, boolean synthetic) {}

    private final ConnectorService service;
    private final DataSourceStore store;
    private final ObjectReader reader;
    private final PushService push;
    private final SchemaCatalog schema;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('connectors:manage')")
    public Response create(@Valid @RequestBody CreateRequest r) {
        return response(service.create(r.apiName(), r.connectorType(), r.targetObjectType(), new Settings(r.displayName(), r.config(),
                r.columnMapping(), r.linkMappings(), r.syncIntervalCron(), r.sourceTable(), r.deleteMissing(), r.priority(), null, r.terms() == null ? null : r.terms().value(), r.synthetic())));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('connectors:read')")
    public List<Response> list() {
        return service.all().stream().map(this::response).toList();
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('connectors:read')")
    public Response get(@PathVariable UUID id) {
        return response(service.get(id));
    }

    @PatchMapping("/{id}")
    @PreAuthorize("hasAuthority('connectors:manage')")
    public Response update(@PathVariable UUID id, @Valid @RequestBody UpdateRequest r) {
        return response(service.update(id, new Settings(r.displayName(), r.config(), r.columnMapping(), r.linkMappings(),
                r.syncIntervalCron(), r.sourceTable(), r.deleteMissing(), r.priority(), r.isActive(), r.terms() == null ? null : r.terms().value(), r.synthetic())));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('connectors:manage')")
    public void delete(@PathVariable UUID id) {
        service.delete(id);
    }

    /** Removes in the background what the source delivered. It has to be switched off. */
    @DeleteMapping("/{id}/data")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('connectors:manage')")
    public void removeData(@PathVariable UUID id) {
        service.removeData(id);
    }

    @PostMapping("/{id}/test")
    @PreAuthorize("hasAuthority('connectors:manage')")
    public TestResponse test(@PathVariable UUID id) {
        service.get(id);
        try {
            return new TestResponse(true, service.test(id));
        } catch (OntologyException e) {
            return new TestResponse(false, e.getMessage());
        }
    }

    /** Queues a load. Its progress is in {@code GET /{id}/runs/{runId}}. */
    @PostMapping("/{id}/sync")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('connectors:manage')")
    public SyncRun sync(@PathVariable UUID id, @RequestBody(required = false) SyncRequest r) {
        return service.requestSync(id, r == null ? new SyncRun.Options(false, false) : new SyncRun.Options(r.full(), r.allowMassDelete()));
    }

    @GetMapping("/{id}/runs")
    @PreAuthorize("hasAuthority('connectors:read')")
    public List<SyncRun> runs(@PathVariable UUID id, @RequestParam(defaultValue = "20") int limit) {
        service.get(id);
        return store.runs(id, limit);
    }

    @GetMapping("/{id}/runs/{runId}")
    @PreAuthorize("hasAuthority('connectors:read')")
    public SyncRun run(@PathVariable UUID id, @PathVariable UUID runId) {
        return store.run(id, runId);
    }

    public record FinishRun(@Size(max = 2000) String error, boolean complete, boolean allowMassDelete) {}

    /** For PUSH: groups the requests of one delivery, see docs/batch.md. */
    @PostMapping("/{id}/runs")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('objects:write')")
    public SyncRun startRun(@PathVariable UUID id) {
        return push.startRun(id);
    }

    @PostMapping("/{id}/runs/{runId}/finish")
    @PreAuthorize("hasAuthority('objects:write')")
    public SyncRun finishRun(@PathVariable UUID id, @PathVariable UUID runId, @Valid @RequestBody FinishRun r) {
        return push.finishRun(id, runId, r.error() == null || r.error().isBlank() ? null : r.error(), r.complete(), r.allowMassDelete());
    }

    /** Records that did not fit, with the reasons. */
    @GetMapping("/{id}/rejected-records")
    @PreAuthorize("hasAuthority('connectors:manage')")
    public List<RejectedRecord> rejected(@PathVariable UUID id, @RequestParam(defaultValue = "100") int limit) {
        service.get(id);
        return reader.raw("rejected records", store.rejected(id, limit), RejectedRecord::id);
    }

    @GetMapping("/{id}/schema")
    @PreAuthorize("hasAuthority('connectors:manage')")
    public Inspection inspect(@PathVariable UUID id) {
        return service.inspect(id);
    }

    /** Columns of a source that is not saved yet, to prepare the mapping. */
    @PostMapping("/inspect")
    @PreAuthorize("hasAuthority('connectors:manage')")
    public Inspection inspect(@Valid @RequestBody InspectRequest r) {
        return service.inspect(r.connectorType(), r.config());
    }

    private Response response(DataSource s) {
        String type = s.objectTypeId() == null ? null : schema.type(s.objectTypeId()).name();
        return new Response(s.id(), s.apiName(), s.displayName(), s.type(), type, s.config(), s.columnMapping(), s.linkMappings(), s.cron(),
                s.sourceTable(), s.deleteMissing(), s.priority(), s.active(), s.runningUntil() != null && s.runningUntil().isAfter(Instant.now()),
                s.consecutiveFailures(), s.nextRunAt(), s.lastSyncedAt(), s.createdAt(), s.terms(), s.overdueSince(), s.synthetic());
    }
}
