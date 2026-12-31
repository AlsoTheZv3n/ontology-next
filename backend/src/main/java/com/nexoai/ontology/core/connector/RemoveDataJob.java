package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.LinkService;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.observation.ObservationStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.UUID;
import java.util.function.IntSupplier;

/** Removes what a data source delivered, in portions, so that it can go on after an interruption. */
@Component
@RequiredArgsConstructor
@Slf4j
class RemoveDataJob implements JobHandler {

    static final String TYPE = "REMOVE_SOURCE_DATA";
    private static final int VALUES = 20_000, OBJECTS = 500;

    private final DataSourceStore sources;
    private final ObservationStore observations;
    private final LinkService links;
    private final ObjectWriter objects;
    private final JdbcTemplate jdbc;

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void handle(JsonNode payload) {
        UUID id = UUID.fromString(payload.path("dataSourceId").asString());
        DataSource source;
        try {
            source = sources.get(id);
        } catch (OntologyException e) {
            return;   // deleted meanwhile
        }
        if (source.active()) {
            log.info("The data of source {} stays, because it was switched on again", id);
            return;
        }
        ChangeSource origin = ChangeSource.connector(id, source.apiName());
        int values = all(() -> observations.deleteFromSource(id, VALUES)), removedLinks = all(() -> links.deleteFromSource(id, OBJECTS, origin)), records = 0;
        for (UUID type : jdbc.queryForList("SELECT DISTINCT object_type_id FROM object_sources WHERE data_source_id = ?", UUID.class, id)) {
            records += all(() -> objects.deleteFromSource(id, type, OBJECTS, origin));
        }
        jdbc.update("DELETE FROM rejected_records WHERE data_source_id = ?", id);
        log.info("Removed {} values, {} links and {} records of data source {}", values, removedLinks, records, id);
    }

    private static int all(IntSupplier portion) {
        int total = 0;
        for (int count = portion.getAsInt(); count > 0; count = portion.getAsInt()) total += count;
        return total;
    }
}
