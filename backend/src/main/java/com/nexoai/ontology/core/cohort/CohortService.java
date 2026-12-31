package com.nexoai.ontology.core.cohort;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.cohort.CohortQuery.Code;
import com.nexoai.ontology.core.cohort.CohortQuery.Outcome;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.security.CurrentUser;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Cohorts that somebody saved, and every answer that was given. */
@Service
@RequiredArgsConstructor
public class CohortService {

    public record Cohort(UUID id, String name, String description, CohortDefinition definition, String createdBy, Instant updatedAt) {}

    /**
     * An answer with all that is needed to get it again.
     *
     * @param cohortId    null if the definition was not saved
     * @param criteria    the definition in words
     * @param asOf        the day that ages and periods refer to
     * @param dataAt      when the data was read
     * @param codes       the codes of the data that each criterion covers
     * @param patients    null if there are fewer than {@code fewerThan}
     * @param population  all patients that the reader sees
     * @param fingerprint two answers with the same one are about the same patients; null together with {@code patients}
     */
    public record Run(UUID id, UUID cohortId, CohortDefinition definition, List<String> criteria, LocalDate asOf, Instant dataAt, List<List<Code>> codes, Integer patients, Integer fewerThan,
                      int population, String fingerprint, String runBy) {}

    private static final int MAX_RUNS = 100;

    private final ObjectReader reader;
    private final AuditEventService audit;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;

    // Definitions --------------------------------------------------------------------------------------

    public List<Cohort> all() {
        return jdbc.query("SELECT * FROM cohorts ORDER BY name", cohort());
    }

    public Cohort get(UUID id) {
        return jdbc.query("SELECT * FROM cohorts WHERE id = ?", cohort(), id).stream().findFirst().orElseThrow(() -> OntologyException.notFound("Cohort", id));
    }

    private RowMapper<Cohort> cohort() {
        return (rs, i) -> new Cohort(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("description"), mapper.readValue(rs.getString("definition"), CohortDefinition.class),
                rs.getString("created_by"), rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    /** @param id null for a new one */
    public Cohort save(UUID id, String name, String description, CohortDefinition definition) {
        String json = mapper.writeValueAsString(definition);
        try {
            if (id == null) {
                return get(jdbc.queryForObject("INSERT INTO cohorts (name, description, definition, created_by) VALUES (?, ?, ?::jsonb, ?) RETURNING id", UUID.class, name, description, json,
                        TenantContext.getCurrentUser()));
            }
            get(id);
            jdbc.update("UPDATE cohorts SET name = ?, description = ?, definition = ?::jsonb, updated_at = now() WHERE id = ?", name, description, json, id);
            return get(id);
        } catch (DuplicateKeyException e) {
            throw new OntologyException(ErrorCode.CONFLICT, "There is a cohort " + name + " already");
        }
    }

    /** With its answers. */
    public void delete(UUID id) {
        get(id);
        jdbc.update("DELETE FROM cohorts WHERE id = ?", id);
    }

    // Answers ------------------------------------------------------------------------------------------

    /**
     * Counts the patients.
     *
     * @param cohortId null for a definition that is not saved
     * @param asOf     null for today
     */
    public Run run(UUID cohortId, CohortDefinition definition, LocalDate asOf) {
        LocalDate day = asOf == null ? LocalDate.now(clock) : asOf;
        Instant now = clock.instant();
        Outcome found = reader.cohort(definition, day);
        UUID id = jdbc.queryForObject("""
                INSERT INTO cohort_runs (cohort_id, definition, as_of, data_at, codes, patients, population, fingerprint, run_by)
                VALUES (?, ?::jsonb, ?, ?, ?::jsonb, ?, ?, ?, ?) RETURNING id
                """, UUID.class, cohortId, mapper.writeValueAsString(definition), day, now.atOffset(ZoneOffset.UTC), mapper.writeValueAsString(found.codes()), found.patients(), found.population(),
                found.fingerprint(), TenantContext.getCurrentUser());
        return jdbc.queryForObject("SELECT * FROM cohort_runs WHERE id = ?", run(), id);
    }

    /** Own answers, the latest ones first. Those of others can be about patients that the reader may not see. */
    public List<Run> runs(UUID cohortId) {
        return jdbc.query("SELECT * FROM cohort_runs WHERE (?::uuid IS NULL OR cohort_id = ?) AND run_by = ? ORDER BY data_at DESC LIMIT " + MAX_RUNS, run(), cohortId, cohortId,
                TenantContext.getCurrentUser());
    }

    private RowMapper<Run> run() {
        int minimum = minimum();
        boolean exact = CurrentUser.has(Permission.COHORTS_MEMBERS);
        return (rs, i) -> {
            CohortDefinition definition = mapper.readValue(rs.getString("definition"), CohortDefinition.class);
            int patients = rs.getInt("patients");
            boolean hidden = !exact && patients < minimum;
            return new Run(rs.getObject("id", UUID.class), rs.getObject("cohort_id", UUID.class), definition, definition.describe(), rs.getObject("as_of", LocalDate.class),
                    rs.getObject("data_at", OffsetDateTime.class).toInstant(), mapper.readValue(rs.getString("codes"), new TypeReference<>() {}), hidden ? null : patients, hidden ? minimum : null,
                    rs.getInt("population"), hidden ? null : rs.getString("fingerprint"), rs.getString("run_by"));
        };
    }

    // Small numbers --------------------------------------------------------------------------------------

    /** Counts below this are shown only to those who may see the patients themselves. 0: all are shown. */
    public int minimum() {
        return jdbc.queryForObject("SELECT min_cohort_size FROM tenants WHERE id = ?", Integer.class, TenantContext.getTenantId());
    }

    public void setMinimum(int minimum) {
        if (minimum < 0 || minimum > 100) throw CohortDefinition.invalid("The minimum has to be between 0 and 100");
        jdbc.update("UPDATE tenants SET min_cohort_size = ? WHERE id = ?", minimum, TenantContext.getTenantId());
        audit.record("PRIVACY", "MINIMUM_COHORT_SIZE_CHANGED", "tenant", TenantContext.getTenantId(), Map.of("minimum", minimum));
    }
}
