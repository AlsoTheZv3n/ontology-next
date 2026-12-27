package com.nexoai.ontology.core.files;

import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Deletes files that nobody needs any more. */
@Component
@RequiredArgsConstructor
@Slf4j
class FileCleanup {

    private final SystemWork systemWork;
    private final FileStorage files;

    @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT1H")
    void run() {
        for (var tenant : systemWork.activeTenants()) {
            TenantContext.runAs(tenant, "system:files", () -> {
                int deleted = files.deleteExpired();
                if (deleted > 0) log.info("Deleted {} expired files of tenant {}", deleted, tenant);
            });
        }
    }
}
