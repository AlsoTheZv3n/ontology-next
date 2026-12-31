package com.nexoai.ontology.core.llm;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Which language models may receive data of a workspace. An owner decides; without a decision, real medical data stays on the installation. */
@Component
@RequiredArgsConstructor
public class LlmPolicy {

    /** Stands for every provider that the operator runs. */
    public static final String LOCAL = "local";
    private static final String COLUMNS = "api_name, llm_providers, medical_data";

    private final JdbcTemplate jdbc;
    private final AuditEventService audit;

    /** @return names of providers, or {@link #LOCAL}; null for any */
    @Transactional(readOnly = true)
    public List<String> allowed() {
        return jdbc.queryForObject("SELECT " + COLUMNS + " FROM tenants WHERE id = ?", (rs, i) -> allowed(rs), TenantContext.getTenantId());
    }

    /** Workspaces that do not allow every provider, by their name. */
    Map<String, List<String>> restrictions() {
        Map<String, List<String>> restricted = new TreeMap<>();
        jdbc.query("SELECT " + COLUMNS + " FROM tenants WHERE is_active AND (llm_providers IS NOT NULL OR medical_data = 'REAL')", rs -> {
            restricted.put(rs.getString("api_name"), allowed(rs));
        });
        return restricted;
    }

    private static List<String> allowed(ResultSet rs) throws SQLException {
        Array stored = rs.getArray("llm_providers");
        if (stored != null) return List.of((String[]) stored.getArray());
        return rs.getString("medical_data").equals("REAL") ? List.of(LOCAL) : null;
    }

    static boolean allows(List<String> allowed, String provider, boolean local) {
        return allowed == null || allowed.contains(provider) || local && allowed.contains(LOCAL);
    }

    /** @param providers null to go back to the default */
    @Transactional
    public void allow(List<String> providers) {
        String[] names = null;
        if (providers != null) {
            for (String name : providers) {
                if (!name.equals(LOCAL) && !LlmGateway.PROVIDERS.contains(name)) {
                    throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Unknown provider " + name + ". Use " + LOCAL + ", " + String.join(", ", LlmGateway.PROVIDERS));
                }
            }
            names = new TreeSet<>(providers).toArray(String[]::new);
        }
        jdbc.update("UPDATE tenants SET llm_providers = ? WHERE id = ?", names, TenantContext.getTenantId());
        audit.record("PRIVACY", "LANGUAGE_MODELS_CHANGED", "tenant", TenantContext.getTenantId(), Map.of("allowed", names == null ? "default" : List.of(names)));
    }
}
