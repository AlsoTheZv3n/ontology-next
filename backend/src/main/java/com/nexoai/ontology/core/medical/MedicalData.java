package com.nexoai.ontology.core.medical;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

/**
 * Decides whether a workspace may hold clinical data, see docs/adr/0005-medical-data.md. Protects against
 * mistakes: nobody can load real patient data before the installation has been reviewed for it.
 */
@Service
public class MedicalData {

    public enum Policy {
        /** Clinical data is refused. */
        BLOCKED,
        /** An owner has declared that the workspace holds invented data only. */
        SYNTHETIC,
        /** Real patient data. Only the operator can set it, and only if the installation allows it. */
        REAL
    }

    private final JdbcTemplate jdbc;
    private final AuditEventService audit;
    private final boolean realAllowed;

    MedicalData(JdbcTemplate jdbc, AuditEventService audit, @Value("${nexo.medical.real-data:blocked}") String realData) {
        this.jdbc = jdbc;
        this.audit = audit;
        if (!realData.equals("blocked") && !realData.equals("allowed")) {
            throw new IllegalStateException("nexo.medical.real-data (MEDICAL_REAL_DATA) has to be blocked or allowed");
        }
        this.realAllowed = realData.equals("allowed");
    }

    /** {@code REAL} counts as {@code BLOCKED} if the installation no longer allows it. */
    @Transactional(readOnly = true)
    public Policy policy() {
        Policy stored = Policy.valueOf(jdbc.queryForObject("SELECT medical_data FROM tenants WHERE id = ?", String.class, TenantContext.getTenantId()));
        return stored == Policy.REAL && !realAllowed ? Policy.BLOCKED : stored;
    }

    /** An owner declares what the workspace holds. */
    @Transactional
    public Policy declare(boolean synthetic) {
        if (policy() == Policy.REAL) throw new OntologyException(ErrorCode.CONFLICT, "Only the operator can change this workspace, because it holds real medical data");
        return set(TenantContext.getTenantId(), synthetic ? Policy.SYNTHETIC : Policy.BLOCKED);
    }

    /** For the operator of the installation. */
    @Transactional
    public Policy set(UUID tenant, Policy policy) {
        if (policy == Policy.REAL && !realAllowed) {
            throw new OntologyException(ErrorCode.CONFLICT, "This installation does not accept real medical data (MEDICAL_REAL_DATA). docs/adr/0005-medical-data.md says what has to happen first.");
        }
        if (policy == Policy.REAL && !Boolean.TRUE.equals(TenantContext.callAs(tenant, TenantContext.getCurrentUser(), () ->
                jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM tenants WHERE id = ? AND default_profile_id IS NOT NULL)", Boolean.class, tenant)))) {
            throw new OntologyException(ErrorCode.CONFLICT, "The workspace needs a default data profile first, so that nobody sees diagnoses by accident");
        }
        if (jdbc.update("UPDATE tenants SET medical_data = ? WHERE id = ?", policy.name(), tenant) == 0) throw OntologyException.notFound("Tenant", tenant);
        TenantContext.runAs(tenant, TenantContext.getCurrentUser(), () ->
                audit.record("PRIVACY", "MEDICAL_DATA_POLICY_CHANGED", "tenant", tenant, Map.of("policy", policy)));
        return policy;
    }

    /**
     * Has to be called before clinical data is written.
     *
     * @param dataSourceId where it comes from; null for people and programs that write directly
     */
    @Transactional(readOnly = true)
    public void check(UUID dataSourceId) {
        Policy policy = policy();
        if (policy == Policy.BLOCKED) {
            throw new OntologyException(ErrorCode.FORBIDDEN, "This workspace does not accept medical data. An owner can declare that it holds invented data only.");
        }
        if (policy == Policy.SYNTHETIC && dataSourceId != null
                && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT synthetic FROM data_source_definitions WHERE id = ?", Boolean.class, dataSourceId))) {
            throw notSynthetic();
        }
    }

    /** For a data source that is about to be created or changed. */
    @Transactional(readOnly = true)
    public void checkSource(boolean synthetic) {
        Policy policy = policy();
        if (policy == Policy.BLOCKED) check(null);
        if (policy == Policy.SYNTHETIC && !synthetic) throw notSynthetic();
    }

    private static OntologyException notSynthetic() {
        return new OntologyException(ErrorCode.FORBIDDEN, "A source of medical data has to be marked as synthetic, because this workspace holds invented data only");
    }
}
