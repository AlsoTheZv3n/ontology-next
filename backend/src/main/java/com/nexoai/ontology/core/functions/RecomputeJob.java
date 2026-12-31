package com.nexoai.ontology.core.functions;

import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

/** Calculates the computed properties of all objects of a type again after a formula changed, and tidies up the record of executions. */
@Component
class RecomputeJob implements JobHandler {

    private final ObjectWriter objects;
    private final FunctionLog log;
    private final SystemWork systemWork;
    private final Clock clock;
    private final Duration retention;

    RecomputeJob(ObjectWriter objects, FunctionLog log, SystemWork systemWork, Clock clock, @Value("${nexo.functions.log-retention:30d}") Duration retention) {
        this.objects = objects;
        this.log = log;
        this.systemWork = systemWork;
        this.clock = clock;
        this.retention = retention;
    }

    @Override
    public String type() {
        return JobQueue.RECOMPUTE;
    }

    @Override
    public void handle(JsonNode payload) {
        UUID type = UUID.fromString(payload.path("objectTypeId").asString()), last = new UUID(0, 0);
        while (last != null) last = objects.recompute(type, last);
    }

    @Scheduled(cron = "${nexo.functions.upkeep-cron:0 50 3 * * *}")
    void trim() {
        systemWork.activeTenants().forEach(tenant -> TenantContext.runAs(tenant, "system:functions", () -> log.trim(clock.instant().minus(retention))));
    }
}
