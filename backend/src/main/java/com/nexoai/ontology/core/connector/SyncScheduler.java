package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Starts the loads that are due: by schedule, or because someone asked for one. A source is claimed in
 * the database first, so it is loaded once at a time however many instances run.
 */
@Component
@Slf4j
public class SyncScheduler {

    private final SystemWork systemWork;
    private final SyncRunner runner;
    private final DataSourceStore store;
    private final NotificationService notifications;
    private final Clock clock;
    private final Semaphore slots;
    private final ExecutorService executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("sync-", 0).factory());
    private volatile boolean ready;

    SyncScheduler(SystemWork systemWork, SyncRunner runner, DataSourceStore store, NotificationService notifications, Clock clock, @Value("${nexo.sync.concurrency:4}") int concurrency) {
        this.systemWork = systemWork;
        this.runner = runner;
        this.store = store;
        this.notifications = notifications;
        this.clock = clock;
        this.slots = new Semaphore(concurrency);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        ready = true;
    }

    @Scheduled(fixedDelayString = "${nexo.sync.poll-interval:5s}")
    public void startDueSyncs() {
        if (!ready) return;
        int free = slots.drainPermits();
        int used = 0;
        try {
            if (free == 0) return;
            for (SystemWork.Item source : systemWork.claimSyncs(clock.instant(), free, SyncRunner.LEASE)) {
                used++;
                executor.submit(() -> {
                    try {
                        TenantContext.runAs(source.tenantId(), "system:sync", () -> runner.run(source.id()));
                    } catch (RuntimeException e) {
                        // The lease ends by itself, then the source is due again
                        log.error("Load of data source {} could not be recorded", source.id(), e);
                    } finally {
                        slots.release();
                    }
                });
            }
        } finally {
            slots.release(free - used);
        }
    }

    /** Tells the people who manage connectors that a source has stopped delivering, for example because the job that sends its data no longer runs. */
    @Scheduled(fixedDelayString = "${nexo.sync.overdue-check-interval:15m}")
    public void reportOverdue() {
        if (!ready) return;
        for (SystemWork.Item source : systemWork.markOverdueSources(clock.instant())) {
            try {
                TenantContext.runAs(source.tenantId(), "system:sync", () -> {
                    DataSource overdue = store.get(source.id());
                    notifications.notifyHolders(Permission.CONNECTORS_MANAGE, null, EventType.SOURCE_OVERDUE,
                            Map.of("source", overdue.displayName(), "hours", overdue.terms().expectedIntervalHours()), "/connectors/" + source.id(), "overdue:" + source.id());
                });
            } catch (RuntimeException e) {
                log.error("Nobody could be told that the data source {} is overdue", source.id(), e);
            }
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        ready = false;
        executor.shutdown();
        if (!executor.awaitTermination(20, TimeUnit.SECONDS)) executor.shutdownNow();
    }
}
