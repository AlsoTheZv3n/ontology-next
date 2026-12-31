package com.nexoai.ontology.core.domain;

import com.nexoai.ontology.core.schema.TypeDefinition;
import lombok.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LinkType {
    private UUID id;
    private String apiName;
    private String displayName;
    private UUID sourceObjectTypeId;
    private UUID targetObjectTypeId;
    @Builder.Default
    private Cardinality cardinality = Cardinality.ONE_TO_MANY;
    private String description;
    /** What a link itself can say, such as a role or a period. */
    @Builder.Default
    private List<TypeDefinition.Property> properties = List.of();
    private Instant createdAt;
}
