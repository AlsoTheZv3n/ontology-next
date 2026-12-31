package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.adapters.in.graphql.ObjectView;
import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.cohort.CohortDefinition;
import com.nexoai.ontology.core.cohort.CohortService;
import com.nexoai.ontology.core.cohort.CohortService.Cohort;
import com.nexoai.ontology.core.cohort.CohortService.Run;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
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

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Groups of patients, see docs/cohorts.md. */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class CohortController {

    public record CohortRequest(@NotBlank @Size(max = 200) String name, @Size(max = 2000) String description, @NotNull CohortDefinition definition) {}

    /** Either a saved cohort or a definition. @param asOf null for today */
    public record RunRequest(UUID cohortId, CohortDefinition definition, LocalDate asOf) {}

    /** @param limit 50 if left out, 200 at most */
    public record MembersRequest(@NotNull CohortDefinition definition, @NotNull LocalDate asOf, Integer limit, Integer offset) {}

    /** @param minimumCount counts below it are shown only to those who may see the patients; 0 for none */
    public record Settings(int minimumCount) {}

    private final CohortService cohorts;
    private final ObjectReader reader;

    @GetMapping("/cohorts")
    @PreAuthorize("hasAuthority('cohorts:run')")
    public List<Cohort> list() {
        return cohorts.all();
    }

    @PostMapping("/cohorts")
    @PreAuthorize("hasAuthority('cohorts:run')")
    @ResponseStatus(HttpStatus.CREATED)
    public Cohort create(@Valid @RequestBody CohortRequest r) {
        return cohorts.save(null, r.name(), r.description(), r.definition());
    }

    @PutMapping("/cohorts/{id}")
    @PreAuthorize("hasAuthority('cohorts:run')")
    public Cohort update(@PathVariable UUID id, @Valid @RequestBody CohortRequest r) {
        return cohorts.save(id, r.name(), r.description(), r.definition());
    }

    @DeleteMapping("/cohorts/{id}")
    @PreAuthorize("hasAuthority('cohorts:run')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        cohorts.delete(id);
    }

    /** Counts the patients, and keeps the definition and the time with the answer. */
    @PostMapping("/cohorts/runs")
    @PreAuthorize("hasAuthority('cohorts:run')")
    @ResponseStatus(HttpStatus.CREATED)
    public Run run(@RequestBody RunRequest r) {
        if ((r.cohortId() == null) == (r.definition() == null)) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Give either cohortId or definition");
        return cohorts.run(r.cohortId(), r.definition() == null ? cohorts.get(r.cohortId()).definition() : r.definition(), r.asOf());
    }

    /** Own answers from before. */
    @GetMapping("/cohorts/runs")
    @PreAuthorize("hasAuthority('cohorts:run')")
    public List<Run> runs(@RequestParam(required = false) UUID cohortId) {
        return cohorts.runs(cohortId);
    }

    /** The patients themselves. */
    @PostMapping("/cohorts/members")
    @PreAuthorize("hasAuthority('cohorts:members')")
    public List<ObjectView> members(@Valid @RequestBody MembersRequest r) {
        return reader.cohortMembers(r.definition(), r.asOf(), r.limit() == null ? 50 : r.limit(), r.offset() == null ? 0 : r.offset()).stream().map(ObjectView::of).toList();
    }

    @GetMapping("/settings/cohorts")
    @PreAuthorize("hasAuthority('cohorts:run')")
    public Settings settings() {
        return new Settings(cohorts.minimum());
    }

    @PutMapping("/settings/cohorts")
    @PreAuthorize("hasAuthority('privacy:manage')")
    public Settings change(@RequestBody Settings s) {
        cohorts.setMinimum(s.minimumCount());
        return s;
    }
}
