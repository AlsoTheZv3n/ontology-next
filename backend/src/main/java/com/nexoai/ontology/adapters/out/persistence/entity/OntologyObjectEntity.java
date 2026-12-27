package com.nexoai.ontology.adapters.out.persistence.entity;

import org.hibernate.annotations.TenantId;
import com.nexoai.ontology.adapters.out.persistence.type.VectorType;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.Type;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "ontology_objects")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OntologyObjectEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @TenantId
    @Column(name = "tenant_id", nullable = false, updatable = false)
    private UUID tenantId;

    @Column(name = "object_type_id", nullable = false)
    private UUID objectTypeId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "properties", nullable = false, columnDefinition = "jsonb")
    private String properties;

    @Column(name = "schema_version")
    @Builder.Default
    private int schemaVersion = 1;

    @Column(name = "external_id")
    private String externalId;

    @Column(name = "data_source_id")
    private UUID dataSourceId;

    @Type(VectorType.class)
    @Column(name = "embedding", columnDefinition = "vector")
    private float[] embedding;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private Instant updatedAt;

    /** Soft-delete tombstone (V29). Reads of "active" objects MUST filter WHERE deleted_at IS NULL. */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    /** Points to the surviving winner after a merge so external references can redirect (V29). */
    @Column(name = "merged_into")
    private UUID mergedInto;

    @Column(name = "merged_at")
    private Instant mergedAt;

    @Column(name = "merged_by")
    private String mergedBy;
}
