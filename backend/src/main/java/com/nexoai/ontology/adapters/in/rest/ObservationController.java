package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.connector.DataSourceStore;
import com.nexoai.ontology.core.connector.SourceInfo;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.object.ObjectQuery;
import com.nexoai.ontology.core.observation.Frequency;
import com.nexoai.ontology.core.observation.Metric;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.observation.Moments;
import com.nexoai.ontology.core.observation.Observation;
import com.nexoai.ontology.core.observation.ObservationService;
import com.nexoai.ontology.core.observation.ObservationStore.Range;
import com.nexoai.ontology.core.observation.Screener;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/** Metrics and their values over time, see docs/observations.md. */
@RestController
@RequiredArgsConstructor
public class ObservationController {

    public record MetricChange(@Size(max = 255) String displayName, @Size(max = 2000) String description, Sensitivity sensitivity) {}

    public record Values(UUID objectId, String metric, List<Observation> values) {}

    /**
     * @param sortBy     null for the first column
     * @param limit      at most 200
     */
    public record ScreenRequest(@NotBlank String objectType, List<@NotNull FilterInput> filters, List<Screener.@NotNull Condition> conditions,
                                List<Screener.@NotNull Column> columns, Screener.Column sortBy, boolean descending, Integer limit, Integer offset) {}

    public record FilterInput(@NotBlank String property, @NotNull ObjectQuery.Operator operator, JsonNode value) {}

    private final Screener screener;
    private final DataSourceStore sources;
    private final Clock clock;
    private final MetricCatalog metrics;
    private final ObservationService observations;

    @GetMapping("/api/v1/metrics")
    @PreAuthorize("hasAuthority('schema:read')")
    public List<Metric> metrics(@RequestParam(required = false) String objectType) {
        return (objectType == null ? metrics.all() : metrics.of(objectType)).stream().map(MetricCatalog.Entry::metric).toList();
    }

    @PostMapping("/api/v1/metrics")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('schema:write')")
    public Metric create(@Valid @RequestBody Metric metric) {
        return metrics.create(metric).metric();
    }

    @PatchMapping("/api/v1/metrics/{name}")
    @PreAuthorize("hasAuthority('schema:write')")
    public Metric change(@PathVariable String name, @Valid @RequestBody MetricChange c) {
        return metrics.update(name, c.displayName(), c.description(), c.sensitivity()).metric();
    }

    @DeleteMapping("/api/v1/metrics/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('schema:write')")
    public void delete(@PathVariable String name, @RequestParam(defaultValue = "false") boolean withValues) {
        metrics.delete(name, withValues);
    }

    /** Which metrics an object has, each with its last value. */
    @GetMapping("/api/v1/objects/{id}/metrics")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<ObservationService.Overview> overview(@PathVariable UUID id) {
        return observations.overview(id);
    }

    @GetMapping("/api/v1/objects/{id}/observations")
    @PreAuthorize("hasAuthority('objects:read')")
    public Values values(@PathVariable UUID id, @RequestParam String metric, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                         @RequestParam(required = false) Integer latest, @RequestParam(required = false) Frequency frequency,
                         @RequestParam(required = false) String source, @RequestParam(required = false) String knownAt,
                         @RequestParam(defaultValue = "false") boolean history) {
        return new Values(id, metric, observations.read(id, metric, range(from, to, latest, frequency, source, knownAt, history)));
    }

    /** Several metrics of several objects next to each other, at most 200 series. */
    @GetMapping("/api/v1/observations")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<ObservationService.Compared> compare(@RequestParam List<UUID> objectId, @RequestParam List<String> metric, @RequestParam(required = false) String from,
                                                     @RequestParam(required = false) String to, @RequestParam(required = false) Integer latest,
                                                     @RequestParam(required = false) Frequency frequency) {
        return observations.compare(objectId, metric, range(from, to, latest, frequency, null, null, false));
    }

    /** Objects by their properties and the last values of their metrics. */
    @PostMapping("/api/v1/screen")
    @PreAuthorize("hasAuthority('objects:read')")
    public Screener.Result screen(@Valid @RequestBody ScreenRequest r) {
        return screener.screen(new Screener.Request(r.objectType(), r.filters() == null ? List.of() : r.filters().stream()
                .map(f -> new ObjectQuery.Filter(f.property(), f.operator(), f.value())).toList(), r.conditions(), r.columns(), r.sortBy(), r.descending(),
                r.limit() == null ? 50 : r.limit(), r.offset() == null ? 0 : r.offset()));
    }

    /** Where the data comes from, with what has to be said about it. */
    @GetMapping("/api/v1/sources")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<SourceInfo> sources() {
        return sources.all().stream().map(s -> SourceInfo.of(s, clock.instant())).toList();
    }

    private static Range range(String from, String to, Integer latest, Frequency frequency, String source, String knownAt, boolean history) {
        try {
            return new Range(Moments.parse(from), Moments.parse(to), latest, frequency, source, Moments.parse(knownAt), history);
        } catch (IllegalArgumentException e) {
            throw ObservationService.invalid(e);
        }
    }
}
