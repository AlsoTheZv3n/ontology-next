package com.nexoai.ontology.core.crypto;

import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.util.List;

/** After every start: brings all stored secrets under the active encryption key. */
@Component
@RequiredArgsConstructor
@Slf4j
public class SecretUpkeep {

    private final SystemWork systemWork;
    private final List<SecretHolder> holders;

    @Async
    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        int changed = 0;
        for (var tenant : systemWork.activeTenants()) {
            for (SecretHolder holder : holders) {
                try {
                    changed += TenantContext.callAs(tenant, "system:secrets", holder::reseal);
                } catch (RuntimeException e) {
                    log.error("Secrets of tenant {} in {} could not be encrypted again: {}", tenant, holder.getClass().getSimpleName(), e.getMessage());
                }
            }
        }
        if (changed > 0) log.info("Encrypted {} stored secrets with the active key", changed);
    }
}
