package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.domain.object.OntologyObject;

import java.util.List;
import java.util.UUID;

/**
 * Learns of every change to objects and links, in the transaction of the change. What it writes, for
 * example a job, exists exactly if the change does. It must not contact anything outside.
 */
public interface ChangeListener {

    enum Operation { CREATED, UPDATED, DELETED }

    /** @param properties names of the properties that changed */
    record ObjectChange(Operation operation, OntologyObject before, OntologyObject after, List<String> properties) {
        public OntologyObject subject() {
            return after != null ? after : before;
        }
    }

    record LinkChange(boolean created, UUID linkId, String linkType, UUID sourceId, UUID targetId) {}

    default void objectsChanged(List<ObjectChange> changes) {}

    default void linksChanged(List<LinkChange> changes) {}
}
