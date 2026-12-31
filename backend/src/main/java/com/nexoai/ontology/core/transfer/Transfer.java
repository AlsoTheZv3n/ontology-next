package com.nexoai.ontology.core.transfer;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** @param progress number of records per part that are done */
public record Transfer(UUID id, Kind kind, Status status, List<Part> parts, Map<String, Integer> progress, UUID fileId, Long fileSize,
                       String error, String createdBy, Instant createdAt, Instant startedAt, Instant finishedAt) {

    public enum Kind { EXPORT, IMPORT }

    public enum Status { PENDING, RUNNING, COMPLETED, FAILED }

    /** What an export can contain besides the schema. */
    public enum Part { OBJECTS, LINKS, OBSERVATIONS, HISTORY, LINEAGE, COMMENTS, ACTIONS }
}
