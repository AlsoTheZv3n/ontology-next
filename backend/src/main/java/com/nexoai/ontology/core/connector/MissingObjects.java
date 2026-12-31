package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;
import java.util.function.IntConsumer;

/** Deletes the objects of a source that a complete load no longer contained. */
@Component
@RequiredArgsConstructor
class MissingObjects {

    /** A load that would delete more objects than this, and more than half of them, deletes nothing. */
    private static final int HARMLESS = 10;
    private static final int CHUNK = 500;

    private final DataSourceStore store;
    private final ObjectWriter objects;
    private final JdbcTemplate jdbc;

    /**
     * @param startedAt of the load, by the clock of the database; records that arrived since then in another way are kept
     * @param deleted   is called with the number of deleted objects after every portion
     * @return null, or why nothing was deleted
     */
    String delete(DataSource source, UUID run, Instant startedAt, boolean allowMassDelete, ChangeSource origin, IntConsumer deleted) {
        int[] presence = store.presence(source.id(), run, startedAt);
        int known = presence[0], missing = presence[1];
        if (missing > HARMLESS && missing * 2L > known && !allowMassDelete) {
            return missing + " of " + known + " objects were missing in this load. They were not deleted, because a faulty source "
                    + "looks the same. Start the load with allowMassDelete if this is right.";
        }
        for (UUID type : jdbc.queryForList("SELECT DISTINCT object_type_id FROM object_sources WHERE data_source_id = ?", UUID.class, source.id())) {
            int count;
            do {
                count = objects.deleteMissing(source.id(), type, run, startedAt, CHUNK, origin);
                deleted.accept(count);
            } while (count == CHUNK);
        }
        return null;
    }
}
