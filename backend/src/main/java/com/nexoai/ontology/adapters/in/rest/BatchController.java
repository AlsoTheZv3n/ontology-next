package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.connector.DataSource;
import com.nexoai.ontology.core.connector.PushService;
import com.nexoai.ontology.core.connector.PushService.Item;
import com.nexoai.ontology.core.connector.PushService.Options;
import com.nexoai.ontology.core.connector.PushService.Totals;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.json.JsonLines;
import com.nexoai.ontology.core.observation.ObservationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.unit.DataSize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Creates and updates many objects with their links, or values over time, see docs/batch.md. Items that do not fit are reported, the others are written. */
@RestController
@RequiredArgsConstructor
public class BatchController {

    private static final int MAX_ITEMS = 1_000;
    private static final int PORTION = 500;
    private static final int MAX_VALUES = 10_000;
    private static final int VALUE_PORTION = 5_000;

    /** @param rejections the first 1000 of {@code rejected} */
    public record BatchResult(int created, int updated, int unchanged, int deleted, int changedLinks, int waitingLinks, int rejected,
                              List<PushService.Rejected> rejections) {
        static BatchResult of(Totals t) {
            return new BatchResult(t.created, t.updated, t.unchanged, t.deleted, t.changedLinks, t.waitingLinks, t.rejected, t.rejections);
        }
    }

    public record BatchRequest(String source, UUID run, boolean replaceLinks, @NotNull @Size(max = MAX_ITEMS) List<@NotNull Item> items) {}

    /** @param restated values that took the place of another one for the same period */
    public record ObservationResult(int created, int restated, int unchanged, int rejected, List<ObservationService.Rejected> rejections) {
        static ObservationResult of(ObservationService.Totals t) {
            return new ObservationResult(t.created, t.restated, t.unchanged, t.rejected, t.rejections);
        }
    }

    public record ObservationRequest(String source, UUID run, @NotNull @Size(max = MAX_VALUES) List<ObservationService.@NotNull Item> items) {}

    private final PushService push;
    private final ObjectReader reader;
    private final ObservationService observations;
    private final ObjectMapper mapper;

    @Value("${nexo.files.max-upload-size}")
    private DataSize maxSize;

    @PostMapping(path = "/api/v1/objects/batch", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("hasAuthority('objects:write')")
    public BatchResult batch(@Valid @RequestBody BatchRequest r) {
        Options options = new Options(r.source(), r.run(), r.replaceLinks());
        DataSource source = push.source(options.source(), options.run());
        Totals totals = new Totals();
        for (int from = 0; from < r.items().size(); from += PORTION) {
            List<Item> portion = r.items().subList(from, Math.min(from + PORTION, r.items().size()));
            requireWrite(portion);
            push.write(source, portion, from, options, totals);
        }
        return BatchResult.of(totals);
    }

    /** One item per line. Portions are written while the rest is still arriving, so an error leaves the first ones in place. */
    @PostMapping(path = "/api/v1/objects/batch", consumes = MediaType.APPLICATION_NDJSON_VALUE)
    @PreAuthorize("hasAuthority('objects:write')")
    public BatchResult stream(@RequestParam(required = false) String source, @RequestParam(required = false) UUID run,
                              @RequestParam(defaultValue = "false") boolean replaceLinks, InputStream body) throws IOException {
        Options options = new Options(source, run, replaceLinks);
        DataSource from = push.source(options.source(), options.run());
        Totals totals = new Totals();
        List<Item> portion = new ArrayList<>();
        int[] written = {0};
        try {
            JsonLines.read(body, mapper, Item.class, maxSize.toBytes(), item -> {
                portion.add(item);
                if (portion.size() == PORTION) written[0] += flush(from, portion, written[0], options, totals);
            });
        } catch (JsonLines.InvalidLine e) {
            throw new OntologyException(ErrorCode.INVALID_REQUEST, e.getMessage() + ". " + written[0] + " items before it were processed.");
        }
        flush(from, portion, written[0], options, totals);
        return BatchResult.of(totals);
    }

    private void requireWrite(List<Item> items) {
        Map<String, Set<String>> properties = new HashMap<>();
        for (Item item : items) {
            if (item.objectType() == null) continue;   // refused later, with a reason
            Set<String> names = properties.computeIfAbsent(item.objectType(), t -> new HashSet<>());
            if (item.properties() != null && item.properties().isObject()) names.addAll(item.properties().propertyNames());
        }
        reader.requireBulkWrite(properties);
    }

    private int flush(DataSource source, List<Item> portion, int offset, Options options, Totals totals) {
        int size = portion.size();
        requireWrite(portion);
        if (size > 0) push.write(source, List.copyOf(portion), offset, options, totals);
        portion.clear();
        return size;
    }

    @PostMapping(path = "/api/v1/observations/batch", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("hasAuthority('objects:write')")
    public ObservationResult observations(@Valid @RequestBody ObservationRequest r) {
        reader.requireValueWrite();
        DataSource source = push.source(r.source(), r.run());
        ObservationService.Totals totals = new ObservationService.Totals();
        for (int from = 0; from < r.items().size(); from += VALUE_PORTION) {
            observations.write(source, r.run(), r.items().subList(from, Math.min(from + VALUE_PORTION, r.items().size())), from, totals);
        }
        return ObservationResult.of(totals);
    }

    /** One value per line. Portions are written while the rest is still arriving. */
    @PostMapping(path = "/api/v1/observations/batch", consumes = MediaType.APPLICATION_NDJSON_VALUE)
    @PreAuthorize("hasAuthority('objects:write')")
    public ObservationResult streamObservations(@RequestParam(required = false) String source, @RequestParam(required = false) UUID run, InputStream body)
            throws IOException {
        reader.requireValueWrite();
        DataSource from = push.source(source, run);
        ObservationService.Totals totals = new ObservationService.Totals();
        List<ObservationService.Item> portion = new ArrayList<>();
        int[] written = {0};
        try {
            JsonLines.read(body, mapper, ObservationService.Item.class, maxSize.toBytes(), item -> {
                portion.add(item);
                if (portion.size() < VALUE_PORTION) return;
                observations.write(from, run, List.copyOf(portion), written[0], totals);
                written[0] += portion.size();
                portion.clear();
            });
        } catch (JsonLines.InvalidLine e) {
            throw new OntologyException(ErrorCode.INVALID_REQUEST, e.getMessage() + ". " + written[0] + " items before it were processed.");
        }
        observations.write(from, run, portion, written[0], totals);
        return ObservationResult.of(totals);
    }
}
