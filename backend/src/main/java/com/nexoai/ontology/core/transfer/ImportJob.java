package com.nexoai.ontology.core.transfer;

import com.nexoai.ontology.core.connector.ConnectorService;
import com.nexoai.ontology.core.connector.ConnectorType;
import com.nexoai.ontology.core.connector.DataSource;
import com.nexoai.ontology.core.connector.DataSourceStore;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.files.FileStorage;
import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.json.JsonLines;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.LinkService;
import com.nexoai.ontology.core.object.LinkService.ExternalRef;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.object.ObjectWriter.SourceRecord;
import com.nexoai.ontology.core.observation.ObservationService;
import com.nexoai.ontology.core.schema.SchemaBundle;
import com.nexoai.ontology.core.schema.SchemaBundleService;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.transfer.Transfer.Status;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Reads an export: schema, objects, links and values over time. Objects get new ids; the old ones stay known as external ids,
 * so importing a file twice changes nothing. History, lineage, comments and actions describe what happened
 * elsewhere and are not taken over.
 */
@Component
@RequiredArgsConstructor
class ImportJob implements JobHandler {

    static final String TYPE = "IMPORT";
    private static final int BATCH = 500;
    private static final long MAX_BYTES = 20L * 1024 * 1024 * 1024;
    private static final int MAX_LINE = 20 * 1024 * 1024;
    private static final ChangeSource SOURCE = ChangeSource.system("import");

    private final TransferStore store;
    private final FileStorage files;
    private final SchemaBundleService bundles;
    private final SchemaCatalog schema;
    private final ObjectWriter writer;
    private final LinkService links;
    private final ObservationService observations;
    private final ConnectorService connectors;
    private final DataSourceStore sources;
    private final ObjectMapper mapper;

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public int maxAttempts() {
        return 1;
    }

    @Override
    public void handle(JsonNode payload) throws IOException {
        UUID id = UUID.fromString(payload.path("transferId").asString());
        Transfer transfer = store.get(id);
        store.start(id);
        Map<String, Integer> progress = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(files.open(transfer.fileId()), StandardCharsets.UTF_8)) {
            InputStream limited = new Limited(zip);
            ZipEntry entry = zip.getNextEntry();
            if (entry == null || !entry.getName().equals("manifest.json")) throw invalid("This is not an export of this platform");
            JsonNode manifest = mapper.readTree(limited.readNBytes(100_000));
            if (!manifest.path("format").asString("").equals(ExportJob.FORMAT) || manifest.path("version").asInt() != 1) {
                throw invalid("This export has another format or version");
            }
            while ((entry = zip.getNextEntry()) != null) {
                switch (entry.getName()) {
                    case "schema.json" -> progress.put("schema", bundles.install(mapper.readValue(limited.readNBytes(MAX_LINE), SchemaBundle.class)).created().size());
                    case "objects.jsonl" -> objects(limited, id, progress);
                    case "links.jsonl" -> links(limited, id, progress);
                    case "observations.jsonl" -> observations(limited, id, progress);
                    default -> { }
                }
                store.progress(id, progress);
            }
        } catch (JacksonException e) {
            throw invalid("The file contains invalid JSON: " + e.getOriginalMessage());
        }
        store.finish(id, Status.COMPLETED, null, null);
    }

    @Override
    public void givenUp(JsonNode payload, String error) {
        store.finish(UUID.fromString(payload.path("transferId").asString()), Status.FAILED, null, error);
    }

    private void objects(InputStream in, UUID id, Map<String, Integer> progress) throws IOException {
        Map<String, List<SourceRecord>> byType = new LinkedHashMap<>();
        lines(in, line -> {
            String type = line.path("type").asString("");
            List<SourceRecord> batch = byType.computeIfAbsent(type, t -> new ArrayList<>());
            batch.add(new SourceRecord(line.path("id").asString(""), line.path("properties")));
            if (batch.size() >= BATCH) {
                write(type, batch, progress);
                store.progress(id, progress);
            }
        });
        byType.forEach((type, batch) -> write(type, batch, progress));
    }

    private void write(String type, List<SourceRecord> batch, Map<String, Integer> progress) {
        if (batch.isEmpty()) return;
        var result = writer.upsertAll(schema.type(type), null, batch, null, false, SOURCE);
        progress.merge("objects", batch.size() - result.rejected().size(), Integer::sum);
        if (!result.rejected().isEmpty()) progress.merge("rejectedObjects", result.rejected().size(), Integer::sum);
        batch.clear();
    }

    private void links(InputStream in, UUID id, Map<String, Integer> progress) throws IOException {
        Map<String, List<LinkService.Pair>> byType = new LinkedHashMap<>();
        lines(in, line -> {
            String type = line.path("type").asString("");
            var batch = byType.computeIfAbsent(type, t -> new ArrayList<>());
            batch.add(new LinkService.Pair(new ExternalRef(null, line.path("sourceId").asString("")), new ExternalRef(null, line.path("targetId").asString("")),
                    line.has("properties") ? line.path("properties") : mapper.createObjectNode()));
            if (batch.size() >= BATCH) {
                connect(type, batch, progress);
                store.progress(id, progress);
            }
        });
        byType.forEach((type, batch) -> connect(type, batch, progress));
    }

    private void connect(String type, List<LinkService.Pair> batch, Map<String, Integer> progress) {
        if (batch.isEmpty()) return;
        int connected = links.connect(schema.link(type), batch, SOURCE);
        progress.merge("links", connected, Integer::sum);
        if (connected < batch.size()) progress.merge("rejectedLinks", batch.size() - connected, Integer::sum);
        batch.clear();
    }

    private record Origin(String source, String objectType) {}

    private void observations(InputStream in, UUID id, Map<String, Integer> progress) throws IOException {
        Map<Origin, List<ObservationService.Item>> batches = new LinkedHashMap<>();
        lines(in, line -> {
            Origin origin = new Origin(line.path("dataSource").asString(null), line.path("objectType").asString(""));
            var batch = batches.computeIfAbsent(origin, o -> new ArrayList<>());
            batch.add(new ObservationService.Item(null, origin.objectType(), line.path("objectId").asString(""), null, line.path("metric").asString(null),
                    line.path("start").asString(null), line.path("end").asString(null), line.path("value").isNumber() ? line.path("value").decimalValue() : null,
                    line.path("unit").asString(null), line.path("currency").asString(null), line.path("reference").asString(null), line.path("knownFrom").asString(null)));
            if (batch.size() >= BATCH) {
                store(origin, batch, progress);
                store.progress(id, progress);
            }
        });
        batches.forEach((origin, batch) -> store(origin, batch, progress));
    }

    private void store(Origin origin, List<ObservationService.Item> batch, Map<String, Integer> progress) {
        if (batch.isEmpty()) return;
        // Objects are known by the ids of the export, not by those at the source of the value
        Set<ExternalRef> refs = new HashSet<>();
        batch.forEach(i -> refs.add(new ExternalRef(null, i.externalId())));
        Map<ExternalRef, UUID> ids = links.find(schema.type(origin.objectType()).id(), refs);
        List<ObservationService.Item> items = batch.stream().filter(i -> ids.containsKey(new ExternalRef(null, i.externalId())))
                .map(i -> new ObservationService.Item(ids.get(new ExternalRef(null, i.externalId())), null, null, null, i.metric(), i.start(), i.end(), i.value(),
                        i.unit(), i.currency(), i.reference(), i.publishedAt())).toList();
        ObservationService.Totals totals = new ObservationService.Totals();
        observations.write(origin.source() == null ? null : source(origin.source()), null, items, 0, totals);
        int rejected = batch.size() - items.size() + totals.rejected;
        progress.merge("observations", batch.size() - rejected, Integer::sum);
        if (rejected > 0) progress.merge("rejectedObservations", rejected, Integer::sum);
        batch.clear();
    }

    /** Values of different sources stay apart. A source that does not exist here is created without a connection to it. */
    private DataSource source(String name) {
        return sources.byName(name).orElseGet(() -> connectors.create(name, ConnectorType.PUSH, null,
                new ConnectorService.Settings(name, null, null, null, null, null, false, null, true, null, null)));
    }

    private void lines(InputStream in, Consumer<JsonNode> consumer) throws IOException {
        try {
            JsonLines.read(in, mapper, JsonNode.class, Long.MAX_VALUE, consumer);
        } catch (JsonLines.InvalidLine e) {
            throw invalid(e.getMessage());
        }
    }

    /** A small file can unpack to a huge one. */
    private static final class Limited extends FilterInputStream {
        private long total;

        Limited(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count(1);
            return b;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            int n = super.read(target, offset, length);
            if (n > 0) count(n);
            return n;
        }

        private void count(int bytes) {
            total += bytes;
            if (total > MAX_BYTES) throw invalid("The unpacked file is too large");
        }
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
