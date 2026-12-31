package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.tenant.SystemWork;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SyncScheduleTest {

    private static final Instant NOON = Instant.parse("2026-05-01T12:00:00Z");

    private static DataSource source(String cron, int failures) {
        return new DataSource(UUID.randomUUID(), "s", "s", ConnectorType.CSV, JsonNodeFactory.instance.objectNode(), UUID.randomUUID(), Map.of(),
                List.of(), cron, null, true, 100, true, null, null, null, failures, null, null, DataSource.Terms.NONE, null, false);
    }

    @Test
    void the_schedule_decides_and_failures_wait_longer() {
        assertThat(SyncRunner.next(source("0 0 3 * * *", 0), false, NOON)).isEqualTo("2026-05-02T03:00:00Z");
        assertThat(SyncRunner.next(source(null, 0), false, NOON)).isNull();
        String everyMinute = "0 * * * * *";
        assertThat(SyncRunner.next(source(everyMinute, 0), true, NOON)).isEqualTo("2026-05-01T12:01:00Z");
        assertThat(SyncRunner.next(source(everyMinute, 3), true, NOON)).isEqualTo("2026-05-01T12:08:00Z");
        assertThat(SyncRunner.next(source(everyMinute, 50), true, NOON)).isEqualTo("2026-05-01T18:00:00Z");
        assertThat(SyncRunner.next(source("0 0 3 * * *", 3), true, NOON)).isEqualTo("2026-05-02T03:00:00Z");
    }

    /** A clock that moves only when it is told to. */
    private static final class ManualClock extends Clock {
        Instant now = NOON;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void sources_are_claimed_for_the_current_time_and_only_while_slots_are_free() {
        SystemWork work = mock(SystemWork.class);
        SyncRunner runner = mock(SyncRunner.class);
        ManualClock clock = new ManualClock();
        var item = new SystemWork.Item(UUID.randomUUID(), UUID.randomUUID());
        when(work.claimSyncs(any(), anyInt(), any())).thenAnswer(call ->
                call.<Instant>getArgument(0).equals(NOON.plusSeconds(60)) ? List.of(item) : List.of());
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(call -> {
            finish.await();
            return null;
        }).when(runner).run(item.id());

        SyncScheduler scheduler = new SyncScheduler(work, runner, mock(DataSourceStore.class), mock(com.nexoai.ontology.core.notification.NotificationService.class), clock, 1);
        scheduler.startDueSyncs();
        verify(work, never()).claimSyncs(any(), anyInt(), any());   // the application is not ready
        scheduler.start();
        scheduler.startDueSyncs();
        verify(runner, never()).run(any());
        clock.now = NOON.plusSeconds(60);
        scheduler.startDueSyncs();
        verify(runner, timeout(2_000)).run(item.id());
        scheduler.startDueSyncs();
        scheduler.startDueSyncs();
        verify(work, times(2)).claimSyncs(any(), eq(1), any());     // the only slot is taken
        finish.countDown();
        ArgumentCaptor<Duration> lease = ArgumentCaptor.forClass(Duration.class);
        verify(work, times(2)).claimSyncs(any(), anyInt(), lease.capture());
        assertThat(lease.getValue()).isEqualTo(SyncRunner.LEASE);
    }
}
