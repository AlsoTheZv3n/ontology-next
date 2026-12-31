package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.object.ObjectQuery.Filter;
import com.nexoai.ontology.core.object.ObjectQueryService;
import com.nexoai.ontology.core.object.ObjectQueryService.Aggregation;
import com.nexoai.ontology.core.object.ObjectQueryService.Group;
import com.nexoai.ontology.core.reporting.DashboardService;
import com.nexoai.ontology.core.reporting.DashboardService.Dashboard;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ReportingController {

    /** @param property not needed for COUNT */
    public record AggregateRequest(@NotBlank String objectType, @NotNull Aggregation operation, String property, String groupBy,
                                   List<@NotNull Filter> filters) {}

    public record DashboardRequest(@NotBlank @Size(max = 255) String name, @Size(max = 2000) String description, JsonNode widgets, JsonNode layout) {}

    private final ObjectReader reader;
    private final DashboardService dashboards;

    /** The same calculation as the GraphQL field {@code aggregateObjects}. */
    @PostMapping("/reporting/aggregate")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<Group> aggregate(@Valid @RequestBody AggregateRequest r) {
        return reader.aggregate(r.objectType(), r.operation(), r.property(), r.groupBy(), r.filters());
    }

    @GetMapping("/dashboards")
    @PreAuthorize("hasAuthority('reports:read')")
    public List<Dashboard> list() {
        return dashboards.all();
    }

    @PostMapping("/dashboards")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('reports:write')")
    public Dashboard create(@Valid @RequestBody DashboardRequest r) {
        return dashboards.create(r.name(), r.description(), r.widgets(), r.layout());
    }

    @GetMapping("/dashboards/{id}")
    @PreAuthorize("hasAuthority('reports:read')")
    public Dashboard get(@PathVariable UUID id) {
        return dashboards.get(id);
    }

    @PutMapping("/dashboards/{id}")
    @PreAuthorize("hasAuthority('reports:write')")
    public Dashboard update(@PathVariable UUID id, @Valid @RequestBody DashboardRequest r) {
        return dashboards.update(id, r.name(), r.description(), r.widgets(), r.layout());
    }

    @DeleteMapping("/dashboards/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('reports:write')")
    public void delete(@PathVariable UUID id) {
        dashboards.delete(id);
    }
}
