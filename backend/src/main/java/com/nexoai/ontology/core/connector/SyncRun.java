package com.nexoai.ontology.core.connector;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** One load of a data source. PARTIAL means that something was left out; {@code error} says what. */
public record SyncRun(UUID id, UUID dataSourceId, Status status, String requestedBy, int read, int created, int updated,
                      int unchanged, int deleted, int rejected, List<String> ignoredColumns, String error,
                      Instant createdAt, Instant startedAt, Instant finishedAt) {

    public enum Status { QUEUED, RUNNING, SUCCESS, PARTIAL, FAILED }

    /** @param full            ignore the cursor and load everything
     *  @param allowMassDelete delete missing objects even if they are more than half of all */
    public record Options(boolean full, boolean allowMassDelete) {
        static final Options NONE = new Options(false, false);
    }
}
