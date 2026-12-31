package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.observation.Frequency;
import com.nexoai.ontology.core.observation.Metric;
import com.nexoai.ontology.core.observation.MetricCatalog;
import com.nexoai.ontology.core.observation.Moments;
import com.nexoai.ontology.core.observation.Observation;
import com.nexoai.ontology.core.observation.ObservationService;
import com.nexoai.ontology.core.observation.ObservationStore.Range;
import graphql.schema.DataFetchingEnvironment;
import org.dataloader.DataLoader;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.graphql.execution.BatchLoaderRegistry;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/** Metrics, and their values as a field of objects. */
@Controller
class ObservationResolver {

    private static final String LOADER = "observations";

    record RangeInput(String from, String to, Integer latest, Frequency frequency, String source, String knownAt, Boolean history) {
        Range range() {
            try {
                return new Range(Moments.parse(from), Moments.parse(to), latest, frequency, source, Moments.parse(knownAt), Boolean.TRUE.equals(history));
            } catch (IllegalArgumentException e) {
                throw ObservationService.invalid(e);
            }
        }
    }

    private record Key(UUID objectId, String metric, Range range) {}

    private final MetricCatalog metrics;
    private final ObjectReader reader;

    ObservationResolver(MetricCatalog metrics, ObjectReader reader, BatchLoaderRegistry loaders) {
        this.metrics = metrics;
        this.reader = reader;
        loaders.<Key, List<Observation>>forName(LOADER).registerMappedBatchLoader((keys, environment) -> Mono.fromSupplier(() -> load(keys)));
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public List<Metric> getMetrics(@Argument String objectType) {
        return (objectType == null ? metrics.all() : metrics.of(objectType)).stream().map(MetricCatalog.Entry::metric).toList();
    }

    @SchemaMapping(typeName = "OntologyObject", field = "observations")
    @PreAuthorize("hasAuthority('objects:read')")
    public CompletableFuture<List<Observation>> observations(ObjectView source, @Argument String metric, @Argument RangeInput range,
                                                             DataFetchingEnvironment environment) {
        DataLoader<Key, List<Observation>> loader = environment.getDataLoader(LOADER);
        return loader.load(new Key(source.id(), metric, range == null ? Range.latest(Integer.MAX_VALUE, null) : range.range()));
    }

    /** One query per metric and range, however many objects are on the page. */
    private Map<Key, List<Observation>> load(Set<Key> keys) {
        Map<Key, List<Observation>> result = new HashMap<>();
        keys.stream().collect(Collectors.groupingBy(k -> new Key(null, k.metric(), k.range()))).forEach((arguments, group) -> {
            var found = reader.observations(group.stream().map(Key::objectId).toList(), arguments.metric(), arguments.range());
            group.forEach(key -> result.put(key, found.get(key.objectId())));
        });
        return result;
    }
}
