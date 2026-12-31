package com.nexoai.ontology.core.service;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.domain.*;
import com.nexoai.ontology.core.domain.ports.in.*;
import com.nexoai.ontology.core.domain.ports.out.*;
import com.nexoai.ontology.core.exception.*;
import com.nexoai.ontology.core.object.PlanLimits;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.ResealJob;
import com.nexoai.ontology.core.versioning.SchemaVersioningService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class OntologyRegistryService implements
        RegisterObjectTypeUseCase,
        UpdateObjectTypeUseCase,
        QueryObjectTypeUseCase,
        ManagePropertyTypeUseCase,
        ManageLinkTypeUseCase {

    private final ObjectTypeRepository objectTypeRepository;
    private final PropertyTypeRepository propertyTypeRepository;
    private final LinkTypeRepository linkTypeRepository;
    private final SchemaVersioningService schemaVersioningService;
    private final PlanLimits limits;
    private final AuditEventService audit;
    private final ResealJob reseal;
    private final ObjectMapper objectMapper;

    // ── ObjectType Registration ──────────────────────────────────────────

    @Override
    public ObjectType registerObjectType(RegisterObjectTypeCommand command) {
        if (objectTypeRepository.existsByApiName(command.apiName())) {
            throw new DuplicateApiNameException(command.apiName());
        }

        ObjectType objectType = ObjectType.builder()
                .apiName(command.apiName())
                .displayName(command.displayName())
                .description(command.description())
                .icon(command.icon())
                .color(command.color())
                .unknownProperties(command.unknownProperties() == null ? UnknownProperties.REJECT : command.unknownProperties())
                .isActive(true)
                .properties(new ArrayList<>())
                .build();

        if (command.properties() != null) {
            for (PropertyTypeCommand propCmd : command.properties()) {
                PropertyType property = mapPropertyCommand(propCmd);
                objectType.addProperty(property);
            }
        }

        limits.checkObjectTypes();
        ObjectType saved = objectTypeRepository.save(objectType);
        recordVersion(saved, "Created", false);
        return saved;
    }

    // ── ObjectType Update ────────────────────────────────────────────────

    @Override
    public ObjectType updateObjectType(UUID id, UpdateObjectTypeCommand command) {
        ObjectType objectType = findObjectTypeOrThrow(id);

        objectType.setDisplayName(command.displayName());
        objectType.setDescription(command.description());
        objectType.setIcon(command.icon());
        objectType.setColor(command.color());
        ObjectType saved = objectTypeRepository.save(objectType);
        recordVersion(saved, "Changed name, description or appearance", false);
        return saved;
    }

    @Override
    public void deactivateObjectType(UUID id) {
        ObjectType objectType = findObjectTypeOrThrow(id);
        objectType.setActive(false);
        objectTypeRepository.save(objectType);
    }

    // ── ObjectType Query ─────────────────────────────────────────────────

    @Override
    @Transactional(readOnly = true)
    public ObjectType getObjectType(UUID id) {
        return findObjectTypeOrThrow(id);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ObjectType> getAllObjectTypes() {
        return objectTypeRepository.findAllActive();
    }

    // ── PropertyType Management ──────────────────────────────────────────

    @Override
    public PropertyType addProperty(UUID objectTypeId, RegisterObjectTypeUseCase.PropertyTypeCommand command) {
        ObjectType objectType = findObjectTypeOrThrow(objectTypeId);
        PropertyType property = mapPropertyCommand(command);
        objectType.addProperty(property);
        PropertyType saved = propertyTypeRepository.save(property, objectTypeId);
        recordVersion(objectType, "Added property " + property.getApiName(), property.isRequired());
        if (property.getSensitivity() == Sensitivity.IDENTIFYING) reseal.refresh();   // objects can have values from before
        return saved;
    }

    /** Values that exist are encrypted, or decrypted, in the background. */
    @Override
    public PropertyType setSensitivity(UUID objectTypeId, UUID propertyId, Sensitivity sensitivity) {
        ObjectType objectType = findObjectTypeOrThrow(objectTypeId);
        PropertyType property = objectType.getProperties().stream().filter(p -> propertyId.equals(p.getId())).findFirst()
                .orElseThrow(() -> OntologyException.notFound("Property", propertyId));
        Sensitivity before = property.getSensitivity();
        if (before == sensitivity) return property;
        property.setSensitivity(sensitivity);
        PropertyType saved = propertyTypeRepository.save(property, objectTypeId);
        audit.record("SCHEMA", "PROPERTY_SENSITIVITY_CHANGED", "object_type", objectTypeId,
                Map.of("objectType", objectType.getApiName(), "property", property.getApiName(), "from", before, "to", sensitivity));
        if (before == Sensitivity.IDENTIFYING || sensitivity == Sensitivity.IDENTIFYING) reseal.refresh();
        return saved;
    }

    @Override
    public void removeProperty(UUID objectTypeId, UUID propertyId) {
        ObjectType objectType = findObjectTypeOrThrow(objectTypeId);
        PropertyType property = objectType.getProperties().stream().filter(p -> propertyId.equals(p.getId())).findFirst()
                .orElseThrow(() -> OntologyException.notFound("Property", propertyId));
        propertyTypeRepository.deleteById(propertyId);
        objectType.getProperties().remove(property);
        recordVersion(objectType, "Removed property " + property.getApiName(), true);
    }

    /** Objects refer to the version of the schema they were written with. */
    private void recordVersion(ObjectType type, String summary, boolean breaking) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("apiName", type.getApiName());
        snapshot.put("displayName", type.getDisplayName());
        snapshot.put("description", type.getDescription());
        ArrayNode properties = snapshot.putArray("properties");
        for (PropertyType p : type.getProperties()) {
            ObjectNode node = properties.addObject();
            node.put("apiName", p.getApiName());
            node.put("dataType", p.getDataType().name());
            node.put("isRequired", p.isRequired());
            node.put("isPrimaryKey", p.isPrimaryKey());
        }
        schemaVersioningService.createVersion(type.getId(), snapshot, summary, breaking, TenantContext.getCurrentUser());
    }

    // ── LinkType Management ──────────────────────────────────────────────

    @Override
    public LinkType createLinkType(CreateLinkTypeCommand command) {
        if (linkTypeRepository.existsByApiName(command.apiName())) {
            throw new DuplicateApiNameException(command.apiName());
        }
        findObjectTypeOrThrow(command.sourceObjectTypeId());
        findObjectTypeOrThrow(command.targetObjectTypeId());

        LinkType linkType = LinkType.builder()
                .apiName(command.apiName())
                .displayName(command.displayName())
                .sourceObjectTypeId(command.sourceObjectTypeId())
                .targetObjectTypeId(command.targetObjectTypeId())
                .cardinality(command.cardinality() != null ? command.cardinality() : Cardinality.ONE_TO_MANY)
                .description(command.description())
                .properties(command.properties() == null ? List.of() : linkProperties(List.of(), command.properties()))
                .build();

        return linkTypeRepository.save(linkType);
    }

    @Override
    public LinkType addLinkProperty(UUID linkTypeId, PropertyTypeCommand command) {
        LinkType type = linkTypeRepository.findById(linkTypeId).orElseThrow(() -> OntologyException.notFound("Link type", linkTypeId));
        if (command.isRequired()) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "A property that is added later cannot be required");
        type.setProperties(linkProperties(type.getProperties(), List.of(command)));
        return linkTypeRepository.save(type);
    }

    private List<TypeDefinition.Property> linkProperties(List<TypeDefinition.Property> existing, List<PropertyTypeCommand> added) {
        List<TypeDefinition.Property> all = new ArrayList<>(existing);
        for (PropertyTypeCommand command : added) {
            PropertyType p = mapPropertyCommand(command);
            if (p.isPrimaryKey()) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "A link has no primary key");
            if (p.getSensitivity() == Sensitivity.IDENTIFYING) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, "What identifies a person belongs to an object, not to a link");
            }
            if (all.stream().anyMatch(e -> e.name().equals(p.getApiName()))) {
                throw new OntologyException(ErrorCode.CONFLICT, "Property '" + p.getApiName() + "' already exists");
            }
            all.add(new TypeDefinition.Property(p.getApiName(), p.getDisplayName(), p.getDataType(), false, p.isRequired(), p.getDefaultValue(),
                    p.getEnumValues(), p.getDescription(), p.getUnit(), p.getSensitivity(), null));
        }
        return all;
    }

    @Override
    @Transactional(readOnly = true)
    public List<LinkType> getAllLinkTypes() {
        return linkTypeRepository.findAll();
    }

    @Override
    public void deleteLinkType(UUID id) {
        linkTypeRepository.deleteById(id);
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private ObjectType findObjectTypeOrThrow(UUID id) {
        return objectTypeRepository.findById(id)
                .orElseThrow(() -> new ObjectTypeNotFoundException(id));
    }

    private PropertyType mapPropertyCommand(RegisterObjectTypeUseCase.PropertyTypeCommand cmd) {
        boolean hasValues = cmd.enumValues() != null && !cmd.enumValues().isEmpty();
        if (hasValues != (cmd.dataType() == PropertyDataType.ENUM)) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Property '" + cmd.apiName()
                    + (hasValues ? "' lists values but is not an ENUM" : "' needs the list of its values"));
        }
        return PropertyType.builder()
                .apiName(cmd.apiName())
                .displayName(cmd.displayName())
                .dataType(cmd.dataType())
                .isPrimaryKey(cmd.isPrimaryKey())
                .isRequired(cmd.isRequired())
                .isIndexed(cmd.isIndexed())
                .defaultValue(cmd.defaultValue())
                .description(cmd.description())
                .enumValues(hasValues ? cmd.enumValues() : null)
                .unit(cmd.unit() == null || cmd.unit().isBlank() ? null : cmd.unit().trim())
                .sensitivity(cmd.sensitivity() == null ? Sensitivity.NONE : cmd.sensitivity())
                .build();
    }
}
