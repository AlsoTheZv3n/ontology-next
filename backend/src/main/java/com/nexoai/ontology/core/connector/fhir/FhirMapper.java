package com.nexoai.ontology.core.connector.fhir;

import com.nexoai.ontology.core.connector.PushService.Item;
import com.nexoai.ontology.core.connector.PushService.ItemLink;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Turns resources of FHIR R4 into objects and links of the template {@code fhir}. docs/templates/fhir.md has the table.
 * Ids are those of the server, such as {@code Patient/123}.
 */
public final class FhirMapper {

    /** What can be loaded, in the order in which it is loaded: patients first, because lab values belong to them. */
    public static final List<String> RESOURCE_TYPES = List.of("Organization", "Practitioner", "Patient", "Encounter", "Condition", "Observation", "MedicationRequest");

    /** A numeric result of a patient, such as a lab value. It becomes a value over time instead of an object. */
    public record Measurement(String patient, Coding code, String at, BigDecimal value, String unit, String reference) {}

    public record Coding(String system, String code, String display) {
        public String key() {
            return system + "|" + code;
        }
    }

    /** @param concepts codes that were used; they become objects of type Concept */
    public record Mapped(List<Item> items, List<Measurement> measurements, Set<Coding> concepts) {}

    /** The resource cannot be used, with the reason. */
    public static final class Unusable extends RuntimeException {
        Unusable(String message) {
            super(message, null, false, false);
        }
    }

    private static final Set<String> GENDERS = Set.of("male", "female", "other", "unknown");
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final String base;

    /** @param base address of the server; references that begin with it are local ones */
    public FhirMapper(String base) {
        this.base = base.endsWith("/") ? base : base + "/";
    }

    public Mapped map(ObjectNode r) {
        String type = r.path("resourceType").asString(""), id = r.path("id").asString("");
        if (id.isEmpty()) throw new Unusable("The resource has no id");
        String externalId = type + "/" + id;
        Work w = new Work(externalId);
        switch (type) {
            case "Organization" -> w.object("Organization", properties(p -> {
                p.put("name", text(r, "name").or(() -> text(r.path("alias"), 0)).orElse(externalId));
                coding(r.path("type").path(0)).map(c -> c.display() == null ? c.code() : c.display()).ifPresent(t -> p.put("kind", t));
                text(r.path("address").path(0), "city").ifPresent(c -> p.put("city", c));
            }));
            case "Practitioner" -> w.object("Practitioner", properties(p -> {
                p.put("name", name(r.path("name").path(0)).orElse(externalId));
                identifier(r).ifPresent(i -> p.put("identifier", i));
            }));
            case "Patient" -> patient(r, w);
            case "Encounter" -> {
                ObjectNode p = JSON.objectNode();
                text(r, "status").ifPresent(s -> p.put("status", s));
                text(r.path("class"), "code").ifPresent(c -> p.put("kind", c));
                w.coded(p, "type", r.path("type").path(0));
                w.coded(p, "reason", r.path("reasonCode").path(0));
                moment(r.path("period"), "start").ifPresent(t -> p.put("startedAt", t));
                moment(r.path("period"), "end").ifPresent(t -> p.put("endedAt", t));
                w.link("encounter_of", r.path("subject"), "Patient");
                w.link("encounter_at", r.path("serviceProvider"), "Organization");
                w.link("attended_by", r.path("participant").path(0).path("individual"), "Practitioner");
                w.object("Encounter", p);
            }
            case "Condition" -> {
                ObjectNode p = JSON.objectNode();
                w.code(p, r.path("code"), "has_code");
                code(r.path("clinicalStatus")).ifPresent(s -> p.put("clinicalStatus", s));
                code(r.path("verificationStatus")).ifPresent(s -> p.put("verificationStatus", s));
                day(r, "onsetDateTime").or(() -> day(r.path("onsetPeriod"), "start")).ifPresent(d -> p.put("onsetDate", d));
                day(r, "abatementDateTime").or(() -> day(r.path("abatementPeriod"), "end")).ifPresent(d -> p.put("endDate", d));
                day(r, "recordedDate").ifPresent(d -> p.put("recordedDate", d));
                w.link("condition_of", r.path("subject"), "Patient");
                w.link("diagnosed_in", r.path("encounter"), "Encounter");
                w.object("Condition", p);
            }
            case "Observation" -> observation(r, w);
            case "MedicationRequest" -> {
                ObjectNode p = JSON.objectNode();
                w.code(p, r.path("medicationCodeableConcept"), "for_medication");
                text(r, "status").ifPresent(s -> p.put("status", s));
                text(r, "intent").ifPresent(s -> p.put("intent", s));
                day(r, "authoredOn").ifPresent(d -> p.put("prescribedOn", d));
                text(r.path("dosageInstruction").path(0), "text").ifPresent(d -> p.put("dosage", d));
                w.link("prescribed_to", r.path("subject"), "Patient");
                w.link("prescribed_in", r.path("encounter"), "Encounter");
                w.link("prescribed_by", r.path("requester"), "Practitioner");
                w.object("MedicationRequest", p);
            }
            default -> throw new Unusable("Resources of the type " + type + " are not supported");
        }
        return new Mapped(w.items, w.measurements, w.concepts);
    }

    private static void patient(ObjectNode r, Work w) {
        ObjectNode p = JSON.objectNode();
        identifier(r).ifPresent(i -> p.put("identifier", i));
        JsonNode name = official(r.path("name")), address = r.path("address").path(0);
        text(name, "family").ifPresent(f -> p.put("familyName", f));
        String given = name.path("given").valueStream().map(g -> g.asString("")).filter(g -> !g.isBlank()).collect(Collectors.joining(" "));
        if (!given.isEmpty()) p.put("givenName", given);
        text(r, "birthDate").ifPresent(b -> {
            if (b.length() == 10) p.put("birthDate", b);
            if (b.matches("\\d{4}.*")) p.put("birthYear", Integer.parseInt(b.substring(0, 4)));
        });
        text(r, "gender").filter(GENDERS::contains).ifPresent(g -> p.put("sex", g));
        moment(r, "deceasedDateTime").ifPresent(d -> p.put("diedAt", d));
        String street = address.path("line").valueStream().map(l -> l.asString("")).collect(Collectors.joining(", "));
        if (!street.isBlank()) p.put("street", street);
        text(address, "postalCode").ifPresent(c -> p.put("postalCode", c));
        text(address, "city").ifPresent(c -> p.put("city", c));
        text(address, "country").ifPresent(c -> p.put("country", c));
        r.path("telecom").valueStream().filter(t -> t.path("system").asString("").equals("phone")).findFirst().flatMap(t -> text(t, "value")).ifPresent(t -> p.put("phone", t));
        w.link("managed_by", r.path("managingOrganization"), "Organization");
        w.object("Patient", p);
    }

    private void observation(ObjectNode r, Work w) {
        Coding code = coding(r.path("code")).orElse(null);
        String status = r.path("status").asString("");
        String patient = reference(r.path("subject"), "Patient");
        String at = moment(r, "effectiveDateTime").or(() -> moment(r.path("effectivePeriod"), "start")).or(() -> moment(r, "issued")).orElse(null);
        if (status.equals("entered-in-error") || status.equals("cancelled")) return;   // stays away, or goes at the next full load
        if (code != null && patient != null && at != null) {
            boolean measured = measure(w, patient, code, at, r.path("valueQuantity"));
            for (JsonNode component : r.path("component")) {   // such as systolic and diastolic blood pressure
                Coding part = coding(component.path("code")).orElse(null);
                if (part != null) measured |= measure(w, patient, part, at, component.path("valueQuantity"));
            }
            if (measured) return;
        }
        ObjectNode p = JSON.objectNode();
        w.code(p, r.path("code"), "observes");
        p.put("status", status);
        coding(r.path("category").path(0)).ifPresent(c -> p.put("category", c.code()));
        if (at != null) p.put("observedAt", at);
        w.coded(p, "valueCode", r.path("valueCodeableConcept"));
        text(r, "valueString").ifPresent(t -> p.put("valueText", t));
        quantity(r.path("valueQuantity")).ifPresent(q -> p.set("value", q));
        w.link("observation_of", r.path("subject"), "Patient");
        w.link("observed_in", r.path("encounter"), "Encounter");
        w.object("Observation", p);
    }

    private static boolean measure(Work w, String patient, Coding code, String at, JsonNode quantity) {
        if (!quantity.path("value").isNumber() || quantity.has("comparator")) return false;   // "less than 5" is no number
        String unit = text(quantity, "code").or(() -> text(quantity, "unit")).orElse(null);
        w.measurements.add(new Measurement(patient, code, at, quantity.path("value").decimalValue(), unit, w.externalId));
        w.concepts.add(code);
        return true;
    }

    // ------------------------------------------------------------------------------------------------

    private final class Work {
        final String externalId;
        final List<Item> items = new ArrayList<>();
        final List<ItemLink> links = new ArrayList<>();
        final List<Measurement> measurements = new ArrayList<>();
        final Set<Coding> concepts = new java.util.LinkedHashSet<>();

        Work(String externalId) {
            this.externalId = externalId;
        }

        void object(String type, ObjectNode properties) {
            items.add(new Item(type, externalId, properties, links, false));
        }

        void link(String linkType, JsonNode reference, String targetType) {
            String target = reference(reference, targetType);
            if (target != null) links.add(new ItemLink(linkType, targetType, target, null, false, null));
        }

        void coded(ObjectNode properties, String name, JsonNode concept) {
            coding(concept).ifPresent(c -> properties.set(name, coded(c)));
        }

        /** The code that says what the resource is about. It also becomes a link to the concept. */
        void code(ObjectNode properties, JsonNode concept, String linkType) {
            coding(concept).ifPresent(c -> {
                properties.set("code", FhirMapper.coded(c));
                concepts.add(c);
                links.add(new ItemLink(linkType, "Concept", c.key(), null, false, null));
            });
            text(concept, "text").ifPresent(t -> properties.put("text", t));
        }

        private ObjectNode coded(Coding c) {
            return FhirMapper.coded(c);
        }
    }

    public static Item concept(Coding c) {
        ObjectNode properties = JSON.objectNode().put("key", c.key()).put("system", c.system()).put("code", c.code());
        if (c.display() != null) properties.put("display", c.display());
        return new Item("Concept", c.key(), properties, List.of(), false);
    }

    private static ObjectNode coded(Coding c) {
        ObjectNode value = JSON.objectNode().put("system", c.system()).put("code", c.code());
        if (c.display() != null) value.put("display", c.display());
        return value;
    }

    /** The first coding with system and code. */
    static Optional<Coding> coding(JsonNode concept) {
        for (JsonNode c : concept.path("coding")) {
            String system = c.path("system").asString(""), code = c.path("code").asString("");
            if (!system.isBlank() && !code.isBlank()) return Optional.of(new Coding(system, code, text(c, "display").or(() -> text(concept, "text")).orElse(null)));
        }
        return Optional.empty();
    }

    private static Optional<ObjectNode> quantity(JsonNode q) {
        if (!q.path("value").isNumber()) return Optional.empty();
        ObjectNode value = JSON.objectNode();
        value.put("value", q.path("value").decimalValue());
        text(q, "unit").or(() -> text(q, "code")).ifPresent(u -> value.put("unit", u));
        text(q, "code").ifPresent(c -> value.put("code", c));
        text(q, "comparator").ifPresent(c -> value.put("comparator", c));
        return value.has("unit") ? Optional.of(value) : Optional.empty();
    }

    private static Optional<String> code(JsonNode concept) {
        return text(concept.path("coding").path(0), "code");
    }

    /** {@code Patient/123}, or null if the reference does not lead to a resource of this server. */
    String reference(JsonNode reference, String type) {
        String target = reference.path("reference").asString("");
        if (target.startsWith(base)) target = target.substring(base.length());
        int version = target.indexOf("/_history/");
        if (version > 0) target = target.substring(0, version);
        return target.matches(type + "/[A-Za-z0-9.-]{1,64}") ? target : null;
    }

    private static JsonNode official(JsonNode names) {
        return names.valueStream().filter(n -> n.path("use").asString("").equals("official")).findFirst().orElse(names.path(0));
    }

    private static Optional<String> name(JsonNode name) {
        String full = java.util.stream.Stream.of(name.path("prefix"), name.path("given")).flatMap(JsonNode::valueStream).map(n -> n.asString("")).collect(Collectors.joining(" "));
        full = (full + " " + name.path("family").asString("")).trim();
        return full.isEmpty() ? text(name, "text") : Optional.of(full);
    }

    /** The number that people use, such as a medical record number, before the technical ones. */
    private static Optional<String> identifier(ObjectNode r) {
        JsonNode all = r.path("identifier");
        return all.valueStream().filter(i -> code(i.path("type")).filter("MR"::equals).isPresent()).findFirst().or(() -> all.valueStream().findFirst()).flatMap(i -> text(i, "value"));
    }

    private static Optional<String> text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() && !value.stringValue().isBlank() ? Optional.of(value.stringValue()) : Optional.empty();
    }

    private static Optional<String> text(JsonNode node, int index) {
        JsonNode value = node.path(index);
        return value.isString() && !value.stringValue().isBlank() ? Optional.of(value.stringValue()) : Optional.empty();
    }

    /** Dates in FHIR can end with the year or the month; those are left out. */
    private static Optional<String> day(JsonNode node, String field) {
        return text(node, field).filter(t -> t.length() >= 10).map(t -> t.substring(0, 10));
    }

    private static Optional<String> moment(JsonNode node, String field) {
        return text(node, field).flatMap(t -> {
            try {
                return Optional.of(t.length() == 10 ? t + "T00:00:00Z" : OffsetDateTime.parse(t).toInstant().toString());
            } catch (DateTimeParseException e) {
                return Optional.empty();
            }
        });
    }

    private static ObjectNode properties(java.util.function.Consumer<ObjectNode> fill) {
        ObjectNode p = JSON.objectNode();
        fill.accept(p);
        return p;
    }
}
