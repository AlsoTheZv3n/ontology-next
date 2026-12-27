package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.observation.Frequency;
import com.nexoai.ontology.core.observation.Metric;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.observation.Moments;
import com.nexoai.ontology.core.observation.Observation;
import com.nexoai.ontology.core.observation.ObservationService;
import com.nexoai.ontology.core.observation.ObservationStore.Range;
import jakarta.validation.Valid;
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

import java.util.List;
import java.util.UUID;

/** Metrics and their values over time, see docs/observations.md. */
@RestController
@RequiredArgsConstructor
public class ObservationController {

    public record MetricChange(@Size(max = 255) String displayName, @Size(max = 2000) String description, Sensitivity sensitivity) {}

    public record Values(UUID objectId, String metric, List<Observation> values) {}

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
        Range range;
        try {
            range = new Range(Moments.parse(from), Moments.parse(to), latest, frequency, source, Moments.parse(knownAt), history);
        } catch (IllegalArgumentException e) {
            throw ObservationService.invalid(e);
        }
        return new Values(id, metric, observations.read(id, metric, range));
    }
}
