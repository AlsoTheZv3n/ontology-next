package com.nexoai.ontology.core.connector.fhir;

import com.nexoai.ontology.core.connector.DataSource;
import com.nexoai.ontology.core.connector.PushService;
import com.nexoai.ontology.core.connector.PushService.Item;
import com.nexoai.ontology.core.connector.RecordWriter.Outcome;
import com.nexoai.ontology.core.connector.RecordWriter.Rejected;
import com.nexoai.ontology.core.connector.SourceRow;
import com.nexoai.ontology.core.connector.fhir.FhirMapper.Coding;
import com.nexoai.ontology.core.connector.fhir.FhirMapper.Measurement;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.observation.Metric;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.observation.ObservationService;
import com.nexoai.ontology.core.schema.Violation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Writes resources of a FHIR server: objects with their links, codes as objects of their own, and numeric results as values over time. */
@Component
@RequiredArgsConstructor
public class FhirWriter {

    private static final String LOINC = "http://loinc.org";

    private final PushService push;
    private final ObservationService observations;
    private final MetricCatalog metrics;

    /** The state of one load. Codes and metrics that were written once are not written again. */
    public final class Load {
        private final DataSource source;
        private final UUID run;
        private final FhirMapper mapper;
        private final Set<Coding> knownConcepts = new HashSet<>();
        private final Set<String> knownMetrics;

        private Load(DataSource source, UUID run, String base) {
            this.source = source;
            this.run = run;
            this.mapper = new FhirMapper(base);
            this.knownMetrics = metrics.all().stream().map(MetricCatalog.Entry::name).collect(Collectors.toCollection(HashSet::new));
        }

        public Outcome write(List<SourceRow> rows) {
            List<Rejected> rejected = new ArrayList<>();
            List<Item> items = new ArrayList<>();
            List<SourceRow> itemRows = new ArrayList<>(), valueRows = new ArrayList<>();
            List<ObservationService.Item> values = new ArrayList<>();
            Map<String, Item> concepts = new LinkedHashMap<>();
            for (SourceRow row : rows) {
                FhirMapper.Mapped mapped;
                try {
                    mapped = mapper.map(row.fields());
                } catch (FhirMapper.Unusable e) {
                    rejected.add(new Rejected(row, List.of(new Violation("", e.getMessage()))));
                    continue;
                }
                mapped.concepts().stream().filter(knownConcepts::add).forEach(c -> concepts.putIfAbsent(c.key(), FhirMapper.concept(c)));
                mapped.items().forEach(i -> {
                    items.add(i);
                    itemRows.add(row);
                });
                for (Measurement m : mapped.measurements()) {
                    String metric = metric(m);
                    if (knownMetrics.add(metric)) createMetric(metric, m);
                    values.add(new ObservationService.Item(null, "Patient", m.patient(), null, metric, null, m.at(), m.value(), m.unit(), null, m.reference(), null));
                    valueRows.add(row);
                }
            }
            PushService.Totals totals = new PushService.Totals();
            push.write(source, List.copyOf(concepts.values()), 0, new PushService.Options(source.apiName(), run, false), totals);
            int createdConcepts = totals.created, updatedConcepts = totals.updated;
            totals = new PushService.Totals();
            push.write(source, items, 0, new PushService.Options(source.apiName(), run, true), totals);
            totals.rejections.forEach(r -> rejected.add(new Rejected(itemRows.get(r.index()), r.reasons())));
            ObservationService.Totals measured = new ObservationService.Totals();
            if (!values.isEmpty()) observations.write(source, null, values, 0, measured);
            measured.rejections.forEach(r -> rejected.add(new Rejected(valueRows.get(r.index()), r.reasons())));
            return new Outcome(totals.created + measured.created + createdConcepts, totals.updated + measured.restated + updatedConcepts,
                    totals.unchanged + measured.unchanged, rejected);
        }
    }

    public Load start(DataSource source, UUID run, String base) {
        return new Load(source, run, base);
    }

    /** {@code loinc_4548_4}; codes of other systems carry a short form of the system. */
    static String metric(Measurement m) {
        String system = m.code().system().equals(LOINC) ? "loinc" : m.code().system().replaceFirst(".*[/:]", "");
        String name = (system + "_" + m.code().code()).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
        if (!Character.isLetter(name.charAt(0))) name = "m_" + name;
        return name.length() <= 100 ? name : name.substring(0, 100);
    }

    private void createMetric(String name, Measurement m) {
        String display = m.code().display() == null ? m.code().code() : m.code().display();
        try {
            // The unit stays with each value, because laboratories use different ones
            metrics.create(new Metric(name, display.length() <= 255 ? display : display.substring(0, 255), "Result with the code " + m.code().code() + " of " + m.code().system(),
                    null, false, null, "Patient", Sensitivity.CLINICAL));
        } catch (OntologyException e) {
            if (e.code() != ErrorCode.CONFLICT) throw e;   // another load was faster
        }
    }
}
