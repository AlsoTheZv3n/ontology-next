package com.nexoai.ontology.core.domain.ports.in;

import com.nexoai.ontology.core.domain.Cardinality;
import com.nexoai.ontology.core.domain.LinkType;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.PropertyTypeCommand;

import java.util.List;
import java.util.UUID;

public interface ManageLinkTypeUseCase {

    LinkType createLinkType(CreateLinkTypeCommand command);

    /** The links that exist stay as they are, so an added property cannot be required. */
    LinkType addLinkProperty(UUID linkTypeId, PropertyTypeCommand property);

    List<LinkType> getAllLinkTypes();

    void deleteLinkType(UUID id);

    record CreateLinkTypeCommand(
            String apiName,
            String displayName,
            UUID sourceObjectTypeId,
            UUID targetObjectTypeId,
            Cardinality cardinality,
            String description,
            List<PropertyTypeCommand> properties
    ) {}
}
