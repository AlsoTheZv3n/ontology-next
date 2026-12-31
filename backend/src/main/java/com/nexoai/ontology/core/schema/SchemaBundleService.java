package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.domain.LinkType;
import com.nexoai.ontology.core.domain.ObjectType;
import com.nexoai.ontology.core.domain.PropertyType;
import com.nexoai.ontology.core.domain.ports.in.ManageLinkTypeUseCase;
import com.nexoai.ontology.core.domain.ports.in.ManageLinkTypeUseCase.CreateLinkTypeCommand;
import com.nexoai.ontology.core.domain.ports.in.ManagePropertyTypeUseCase;
import com.nexoai.ontology.core.domain.ports.in.QueryObjectTypeUseCase;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.PropertyTypeCommand;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.RegisterObjectTypeCommand;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.functions.ComputedProperties;
import com.nexoai.ontology.core.functions.FunctionService;
import com.nexoai.ontology.core.observation.Metric;
import com.nexoai.ontology.core.observation.MetricCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/** Writes the whole schema of a tenant to a document, and installs such a document. */
@Service
@RequiredArgsConstructor
@Transactional
public class SchemaBundleService {

    /** What an installation did. {@code created} is empty if everything was there already. */
    public record Installation(List<String> created) {}

    private final RegisterObjectTypeUseCase registerTypes;
    private final ManagePropertyTypeUseCase manageProperties;
    private final QueryObjectTypeUseCase queryTypes;
    private final ManageLinkTypeUseCase manageLinks;
    private final SchemaCatalog schema;
    private final MatchRuleService matchRules;
    private final LifecycleService lifecycles;
    private final MetricCatalog metrics;
    private final FunctionService functions;
    private final ComputedProperties computed;

    @Transactional(readOnly = true)
    public SchemaBundle export() {
        Map<UUID, String> names = new HashMap<>();
        List<RegisterObjectTypeCommand> types = queryTypes.getAllObjectTypes().stream().map(t -> {
            names.put(t.getId(), t.getApiName());
            return new RegisterObjectTypeCommand(t.getApiName(), t.getDisplayName(), t.getDescription(), t.getIcon(), t.getColor(),
                    t.getUnknownProperties(), t.getProperties().stream().map(SchemaBundleService::command).toList());
        }).toList();
        List<SchemaBundle.Link> links = manageLinks.getAllLinkTypes().stream()
                .filter(l -> names.containsKey(l.getSourceObjectTypeId()) && names.containsKey(l.getTargetObjectTypeId()))
                .map(l -> new SchemaBundle.Link(l.getApiName(), l.getDisplayName(), names.get(l.getSourceObjectTypeId()),
                        names.get(l.getTargetObjectTypeId()), l.getCardinality(), l.getDescription(),
                        l.getProperties().isEmpty() ? null : l.getProperties().stream().map(p -> new PropertyTypeCommand(p.name(), p.displayName(), p.dataType(), false,
                                p.required(), false, p.defaultValue(), p.description(), p.enumValues(), p.unit(), p.sensitivity())).toList())).toList();
        Map<String, MatchRules> rules = new TreeMap<>();
        schema.types().stream().filter(t -> t.matchRules() != null).forEach(t -> rules.put(t.name(), t.matchRules()));
        Map<String, Lifecycle> states = new TreeMap<>();
        schema.types().stream().filter(t -> t.lifecycle() != null).forEach(t -> states.put(t.name(), t.lifecycle()));
        return new SchemaBundle(types, links, rules, metrics.all().stream().map(MetricCatalog.Entry::metric).toList(), states,
                functions.all().stream().map(f -> new SchemaBundle.Function(f.name(), f.description(), f.parameters(), f.expression())).toList(), formulas());
    }

    private Map<String, Map<String, String>> formulas() {
        Map<String, Map<String, String>> formulas = new TreeMap<>();
        computed.all().forEach(c -> formulas.computeIfAbsent(c.objectType(), t -> new TreeMap<>()).put(c.property(), c.formula()));
        return formulas;
    }

    /**
     * Creates what is missing. Types that exist get the properties they lack; nothing is changed or
     * removed. Fails if something exists with another meaning, for example a property with another type.
     */
    public Installation install(SchemaBundle bundle) {
        List<String> created = new ArrayList<>(), conflicts = new ArrayList<>();
        Map<String, ObjectType> existing = new HashMap<>();
        queryTypes.getAllObjectTypes().forEach(t -> existing.put(t.getApiName(), t));
        for (RegisterObjectTypeCommand wanted : bundle.objectTypes()) {
            ObjectType current = existing.get(wanted.apiName());
            if (current == null) {
                existing.put(wanted.apiName(), registerTypes.registerObjectType(wanted));
                created.add(wanted.apiName());
                continue;
            }
            for (PropertyTypeCommand property : wanted.properties() == null ? List.<PropertyTypeCommand>of() : wanted.properties()) {
                String name = wanted.apiName() + "." + property.apiName();
                var same = current.getProperties().stream().filter(p -> p.getApiName().equals(property.apiName())).findFirst();
                if (same.isEmpty()) {
                    manageProperties.addProperty(current.getId(), property);
                    created.add(name);
                } else if (same.get().getDataType() != property.dataType()) {
                    conflicts.add(name + " is " + same.get().getDataType() + ", not " + property.dataType());
                }
            }
        }
        Map<String, LinkType> links = new HashMap<>();
        manageLinks.getAllLinkTypes().forEach(l -> links.put(l.getApiName(), l));
        for (SchemaBundle.Link wanted : bundle.linkTypes()) {
            UUID source = id(existing, wanted.sourceType()), target = id(existing, wanted.targetType());
            LinkType current = links.get(wanted.apiName());
            if (current == null) {
                manageLinks.createLinkType(new CreateLinkTypeCommand(wanted.apiName(), wanted.displayName(), source, target, wanted.cardinality(), wanted.description(), wanted.properties()));
                created.add(wanted.apiName());
            } else if (!current.getSourceObjectTypeId().equals(source) || !current.getTargetObjectTypeId().equals(target)) {
                conflicts.add("the link type " + wanted.apiName() + " connects other object types");
            } else {
                for (PropertyTypeCommand property : wanted.properties() == null ? List.<PropertyTypeCommand>of() : wanted.properties()) {
                    String name = wanted.apiName() + "." + property.apiName();
                    var same = current.getProperties().stream().filter(p -> p.name().equals(property.apiName())).findFirst();
                    if (same.isEmpty()) {
                        manageLinks.addLinkProperty(current.getId(), property);
                        created.add(name);
                    } else if (same.get().dataType() != property.dataType()) {
                        conflicts.add(name + " is " + same.get().dataType() + ", not " + property.dataType());
                    }
                }
            }
        }
        Map<String, Metric> known = new HashMap<>();
        metrics.all().forEach(m -> known.put(m.name(), m.metric()));
        for (Metric wanted : bundle.metrics()) {
            Metric current = known.get(wanted.apiName());
            if (current == null) {
                metrics.create(wanted);
                created.add(wanted.apiName());
            } else if (current.monetary() != wanted.monetary() || !Objects.equals(current.unit(), wanted.unit())
                    || !Objects.equals(current.objectType(), wanted.objectType())) {
                conflicts.add("the metric " + wanted.apiName() + " has another unit or belongs to another object type");
            }
        }
        if (!conflicts.isEmpty()) {
            throw new OntologyException(ErrorCode.CONFLICT, "The schema does not fit the existing one", conflicts, null);
        }
        queryTypes.getAllObjectTypes();   // writes the new types to the database, where the catalog looks for them
        bundle.matchRules().forEach((name, rules) -> {
            if (schema.type(name).matchRules() == null) matchRules.set(id(existing, name), rules);
        });
        bundle.lifecycles().forEach((name, lifecycle) -> {
            if (schema.type(name).lifecycle() == null) lifecycles.set(id(existing, name), lifecycle);
        });
        List<String> functionNames = functions.all().stream().map(FunctionService.Function::name).toList();
        for (SchemaBundle.Function f : bundle.functions()) {
            if (functionNames.contains(f.name())) continue;
            functions.save(f.name(), f.description(), f.parameters(), f.expression());
            created.add(f.name() + "()");
        }
        bundle.formulas().forEach((name, byProperty) -> byProperty.forEach((property, formula) -> {
            if (schema.type(name).requireProperty(property).formula() == null) {
                computed.set(id(existing, name), queryTypes.getObjectType(id(existing, name)).getProperties().stream().filter(p -> p.getApiName().equals(property)).findFirst().orElseThrow().getId(), formula);
            }
        }));
        return new Installation(created);
    }

    private static UUID id(Map<String, ObjectType> types, String name) {
        ObjectType type = types.get(name);
        if (type == null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "A link type refers to the unknown object type " + name);
        return type.getId();
    }

    private static PropertyTypeCommand command(PropertyType p) {
        return new PropertyTypeCommand(p.getApiName(), p.getDisplayName(), p.getDataType(), p.isPrimaryKey(), p.isRequired(), p.isIndexed(),
                p.getDefaultValue(), p.getDescription(), p.getEnumValues(), p.getUnit(), p.getSensitivity());
    }
}
