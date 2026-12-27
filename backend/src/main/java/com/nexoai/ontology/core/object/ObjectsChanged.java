package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.cdc.ObjectChangeEvent;

import java.util.List;
import java.util.UUID;

/** Published inside the transaction of the change. Listeners that inform others act after commit. */
public record ObjectsChanged(UUID tenantId, List<ObjectChangeEvent> events) {}
