package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class SyncScheduler {

    private final SystemWork systemWork;
    private final ConnectorService connectorService;

    @Scheduled(fixedDelay = 60_000)
    public void checkAndRunPendingSyncs() {
        for (SystemWork.Item source : systemWork.activeDataSources()) {
            TenantContext.runAs(source.tenantId(), "system:sync", () -> {
                try {
                    connectorService.triggerSync(source.id());
                } catch (Exception e) {
                    log.error("Scheduled sync failed for data source {}: {}", source.id(), e.getMessage());
                }
            });
        }
    }
}
