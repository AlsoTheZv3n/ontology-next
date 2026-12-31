package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Limits of the tenant's plan. */
@Component
@RequiredArgsConstructor
public class PlanLimits {

    private static final Duration TRUST = Duration.ofMinutes(1);

    private final JdbcTemplate jdbc;
    /** Free object slots per tenant when they were last counted, minus those used here since. */
    private final Map<UUID, Slots> objectSlots = new ConcurrentHashMap<>();

    private record Slots(long free, Instant countedAt) {}

    /**
     * Checks room for {@code additional} objects. Counting on every write would cost more than the
     * write, so the count is reused for a minute while less than half of the free room is used.
     */
    public void checkObjects(int additional) {
        UUID tenant = TenantContext.getTenantId();
        Slots known = objectSlots.get(tenant);
        if (known != null && known.countedAt().plus(TRUST).isAfter(Instant.now()) && additional * 2L < known.free()) {
            objectSlots.put(tenant, new Slots(known.free() - additional, known.countedAt()));
            return;
        }
        Slots counted = jdbc.queryForObject("""
                SELECT max_objects - (SELECT count(*) FROM ontology_objects WHERE deleted_at IS NULL)
                  FROM tenants WHERE id = ?
                """, (rs, i) -> new Slots(rs.getLong(1), Instant.now()), tenant);
        if (counted.free() < additional) throw exceeded("objects");
        objectSlots.put(tenant, new Slots((counted.free() - additional) / 2, counted.countedAt()));
    }

    public void checkObjectTypes() {
        check("object types", """
                SELECT max_object_types - (SELECT count(*) FROM object_types WHERE is_active) FROM tenants WHERE id = ?
                """);
    }

    public void checkConnectors() {
        check("data sources", """
                SELECT max_connectors - (SELECT count(*) FROM data_source_definitions) FROM tenants WHERE id = ?
                """);
    }

    private void check(String what, String sql) {
        Long free = jdbc.queryForObject(sql, Long.class, TenantContext.getTenantId());
        if (free == null || free < 1) throw exceeded(what);
    }

    private static OntologyException exceeded(String what) {
        return new OntologyException(ErrorCode.LIMIT_EXCEEDED, "Your plan does not allow more " + what);
    }
}
