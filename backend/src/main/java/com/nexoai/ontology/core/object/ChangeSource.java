package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.lineage.LineageService.SourceType;

import java.util.UUID;

/** Where a change came from; recorded in lineage and history. */
public record ChangeSource(SourceType type, String id, String name) {

    public static final ChangeSource USER = new ChangeSource(SourceType.USER, null, "api");

    public static ChangeSource connector(UUID dataSourceId, String name) {
        return new ChangeSource(SourceType.CONNECTOR, dataSourceId.toString(), name);
    }

    public static ChangeSource cdc(UUID dataSourceId, String table) {
        return new ChangeSource(SourceType.CDC, dataSourceId.toString(), table);
    }

    public static ChangeSource action(UUID actionLogId, String action) {
        return new ChangeSource(SourceType.ACTION, actionLogId.toString(), action);
    }

    public static ChangeSource system(String name) {
        return new ChangeSource(SourceType.SYSTEM, null, name);
    }
}
