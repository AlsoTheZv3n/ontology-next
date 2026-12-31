package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/** Forgets whom the placeholders of a conversation stand for, some time after its last message. */
@Component
class PlaceholderUpkeep {

    private final AgentStore store;
    private final SystemWork systemWork;
    private final Clock clock;
    private final Duration retention;

    PlaceholderUpkeep(AgentStore store, SystemWork systemWork, Clock clock, @Value("${nexo.agent.placeholder-retention:24h}") Duration retention) {
        this.store = store;
        this.systemWork = systemWork;
        this.clock = clock;
        this.retention = retention;
    }

    @Scheduled(fixedDelayString = "${nexo.agent.placeholder-check-interval:15m}")
    void run() {
        systemWork.activeTenants().forEach(tenant -> TenantContext.runAs(tenant, "system:agent", () -> store.forgetPlaceholders(clock.instant().minus(retention))));
    }
}
