package com.nexoai.ontology.config.websocket;

import com.nexoai.ontology.core.object.ObjectsChanged;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** Tells connected clients about changes, once they are committed. */
@Component
@RequiredArgsConstructor
class ObjectChangeNotifier {

    /** A bulk load is announced once; clients reload instead of processing thousands of events. */
    private static final int MAX_EVENTS = 100;

    private final WebSocketPublisher publisher;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onChange(ObjectsChanged change) {
        if (change.events().size() > MAX_EVENTS) {
            publisher.publish(change.tenantId(), com.nexoai.ontology.core.cdc.ObjectChangeEvent.of("BULK", null,
                    change.events().getFirst().objectType()));
        } else {
            change.events().forEach(event -> publisher.publish(change.tenantId(), event));
        }
    }
}
