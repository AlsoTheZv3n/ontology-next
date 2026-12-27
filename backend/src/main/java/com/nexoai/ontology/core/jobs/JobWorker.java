package com.nexoai.ontology.core.jobs;

import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Polls the jobs table and runs due jobs on virtual threads, a bounded number at a time. Several
 * instances can run side by side: each job is claimed by one of them.
 */
@Component
@Slf4j
public class JobWorker {

    private static final Duration LEASE = Duration.ofMinutes(15);

    private final SystemWork systemWork;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;
    private final Map<String, JobHandler> handlers;
    private final Semaphore slots;
    private final long pollMillis;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private volatile boolean running;

    public JobWorker(SystemWork systemWork, JdbcTemplate jdbc, ObjectMapper mapper, MeterRegistry meters,
                     List<JobHandler> handlers,
                     @Value("${nexo.jobs.concurrency:4}") int concurrency,
                     @Value("${nexo.jobs.poll-interval:500ms}") Duration pollInterval) {
        this.systemWork = systemWork;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.meters = meters;
        this.handlers = handlers.stream().collect(Collectors.toMap(JobHandler::type, Function.identity()));
        this.slots = new Semaphore(concurrency);
        this.pollMillis = pollInterval.toMillis();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        running = true;
        Thread.ofVirtual().name("job-poller").start(this::poll);
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        executor.shutdown();
        if (!executor.awaitTermination(20, TimeUnit.SECONDS)) executor.shutdownNow();
    }

    private void poll() {
        while (running) {
            int free = slots.drainPermits();
            List<SystemWork.Job> jobs = List.of();
            try {
                if (free > 0) jobs = systemWork.claimJobs(free, LEASE);
            } catch (Exception e) {
                log.warn("Could not fetch jobs: {}", e.getMessage());
            }
            slots.release(free - jobs.size());
            for (SystemWork.Job job : jobs) {
                executor.submit(() -> {
                    try {
                        run(job);
                    } finally {
                        slots.release();
                    }
                });
            }
            if (jobs.isEmpty()) sleep(pollMillis);
        }
    }

    void run(SystemWork.Job job) {
        TenantContext.runAs(job.tenantId(), "system:" + job.type().toLowerCase(), () -> {
            JobHandler handler = handlers.get(job.type());
            try {
                if (handler == null) throw new IllegalStateException("No handler for job type " + job.type());
                handler.handle(mapper.readTree(job.payload()));
                jdbc.update("DELETE FROM jobs WHERE id = ?", job.id());
                count(job, "ok");
            } catch (Exception e) {
                boolean dead = handler == null || job.attempts() >= handler.maxAttempts();
                log.warn("Job {} {} failed (attempt {}{}): {}", job.type(), job.id(), job.attempts(),
                        dead ? ", giving up" : "", e.toString());
                reschedule(job, dead ? JobQueue.DEAD : "PENDING", e.getMessage(),
                        dead ? Duration.ZERO : handler.backoff(job.attempts()));
                if (dead && handler != null) giveUp(handler, job, String.valueOf(e.getMessage()));
                count(job, dead ? "dead" : "retry");
            }
        });
    }

    private void giveUp(JobHandler handler, SystemWork.Job job, String error) {
        try {
            handler.givenUp(mapper.readTree(job.payload()), error);
        } catch (RuntimeException e) {
            log.error("Job {} {} could not be closed", job.type(), job.id(), e);
        }
    }

    private void reschedule(SystemWork.Job job, String status, String error, Duration delay) {
        try {
            jdbc.update("""
                    UPDATE jobs SET status = ?, last_error = left(?, 2000), locked_until = NULL,
                           run_at = now() + ? * interval '1 millisecond' WHERE id = ?
                    """, status, String.valueOf(error), delay.toMillis(), job.id());
        } catch (DuplicateKeyException e) {
            // An equal job is waiting already and does the same work
            jdbc.update("DELETE FROM jobs WHERE id = ?", job.id());
        }
    }

    private void count(SystemWork.Job job, String outcome) {
        meters.counter("nexo.jobs", "type", job.type(), "outcome", outcome).increment();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
