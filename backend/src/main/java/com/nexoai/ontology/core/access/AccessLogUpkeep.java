package com.nexoai.ontology.core.access;

import com.nexoai.ontology.core.access.AccessLog.Verification;
import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

/**
 * Removes old entries of the access logs, and writes where each chain ends to the log of the application. Somebody who
 * cuts off the end of a chain in the database would have to change that as well.
 *
 * Started with {@code --nexo.command=verify-access-log}, the application checks all chains and ends, with exit code 1 if one is broken.
 */
@Component
@Slf4j
public class AccessLogUpkeep implements ApplicationRunner {

    static final String COMMAND = "verify-access-log";

    private final AccessLog accessLog;
    private final SystemWork systemWork;
    private final Clock clock;
    private final ConfigurableApplicationContext application;
    private final int retentionDays;
    private final String command;

    AccessLogUpkeep(AccessLog accessLog, SystemWork systemWork, Clock clock, ConfigurableApplicationContext application,
                    @Value("${nexo.access-log.retention-days:1095}") int retentionDays, @Value("${nexo.command:}") String command) {
        if (retentionDays < 30) throw new IllegalStateException("nexo.access-log.retention-days (ACCESS_LOG_RETENTION_DAYS) has to be at least 30");
        this.accessLog = accessLog;
        this.systemWork = systemWork;
        this.clock = clock;
        this.application = application;
        this.retentionDays = retentionDays;
        this.command = command;
    }

    @Scheduled(cron = "${nexo.access-log.upkeep-cron:0 20 3 * * *}")
    public void run() {
        for (UUID tenant : systemWork.activeTenants()) {
            TenantContext.runAs(tenant, "system:access-log", () -> {
                long removed = accessLog.trim(clock.instant().minus(Duration.ofDays(retentionDays)));
                if (removed > 0) log.info("Access log of workspace {}: removed {} entries older than {} days", tenant, removed, retentionDays);
                report(tenant);
            });
        }
    }

    private boolean report(UUID tenant) {
        Verification v = accessLog.verify();
        if (!v.intact()) log.error("Access log of workspace {} is broken at entry {}: {}", tenant, v.seq(), v.problem());
        else if (v.lastSeq() != null) log.info("Access log of workspace {} is intact: {} entries, the last one is {} with hash {}", tenant, v.entries(), v.lastSeq(), v.lastHash());
        return v.intact();
    }

    @Override
    public void run(ApplicationArguments arguments) {
        if (command.isEmpty()) return;
        if (!command.equals(COMMAND)) throw new IllegalArgumentException("Unknown command " + command);
        boolean intact = true;
        for (UUID tenant : systemWork.activeTenants()) intact &= TenantContext.callAs(tenant, "system:access-log", () -> report(tenant));
        int code = intact ? 0 : 1;
        System.exit(SpringApplication.exit(application, () -> code));
    }
}
