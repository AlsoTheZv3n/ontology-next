package com.nexoai.ontology.core.cdc;

import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Reads change events from a Redis stream, where Debezium Server puts them.
 *
 * Changes of one row have to be applied in their order, so only one instance reads at a time; it holds a
 * lock in Redis that another one takes over when it stops. An event is acknowledged after it was applied or
 * stored as a dead letter. When Redis or the database fails, reading continues later where it stopped.
 */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "nexo.cdc.enabled", havingValue = "true")
public class CdcStream {

    static final String GROUP = "nexo-ontology";
    private static final int COUNT = 200;
    /** Shorter than the timeout for Redis commands. */
    private static final Duration BLOCK = Duration.ofSeconds(1);
    private static final Duration LOCK = Duration.ofSeconds(30);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(1);

    private record Entry(RecordId id, JsonNode value) {}

    private final StringRedisTemplate redis;
    private final CdcProperties properties;
    private final CdcProcessor processor;
    private final DeadLetters deadLetters;
    private final SystemWork systemWork;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;
    private final String name = ManagementFactory.getRuntimeMXBean().getName() + "-" + UUID.randomUUID().toString().substring(0, 8);
    private volatile boolean running;
    private Thread thread;

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        running = true;
        thread = Thread.ofVirtual().name("cdc").start(this::loop);
        log.info("Reading change events from the Redis stream {} as {}", properties.stream(), name);
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        if (thread != null) thread.join(Duration.ofSeconds(10));
        try {
            redis.execute(new DefaultRedisScript<>("if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) end return 0",
                    Long.class), List.of(lockKey()), name);
        } catch (RuntimeException e) {
            log.debug("The lock of the change stream expires by itself: {}", e.getMessage());
        }
    }

    private void loop() {
        int failures = 0;
        while (running) {
            try {
                if (!leads()) {
                    pause(Duration.ofSeconds(2));
                    continue;
                }
                if (failures > 0) log.info("Reading change events works again");
                createGroup();
                if (settlePending()) readNew();
                failures = 0;
            } catch (RuntimeException e) {
                failures++;
                Duration pause = Duration.ofSeconds(Math.min(MAX_BACKOFF.toSeconds(), 1L << Math.min(failures, 6)));
                log.warn("Reading change events failed ({} times in a row), next attempt in {} s: {}", failures, pause.toSeconds(), e.toString());
                meters.counter("nexo.cdc.read.errors").increment();
                pause(pause);
            }
        }
    }

    /** Takes or extends the lock. */
    private boolean leads() {
        Long held = redis.execute(new DefaultRedisScript<>("""
                local owner = redis.call('get', KEYS[1])
                if owner == ARGV[1] then redis.call('pexpire', KEYS[1], ARGV[2]) return 1 end
                if owner then return 0 end
                redis.call('set', KEYS[1], ARGV[1], 'PX', ARGV[2])
                return 1
                """, Long.class), List.of(lockKey()), name, String.valueOf(LOCK.toMillis()));
        return held != null && held == 1;
    }

    private String lockKey() {
        return properties.stream() + ":reader";
    }

    private void createGroup() {
        try {
            stream().createGroup(properties.stream(), ReadOffset.from("0"), GROUP);   // creates the stream as well
        } catch (RedisSystemException e) {
            if (!String.valueOf(e.getCause()).contains("BUSYGROUP")) throw e;
        }
    }

    /**
     * Applies what was read but not acknowledged, by this instance before an error or by one that stopped.
     * Returns whether everything older than the unread events is done.
     */
    private boolean settlePending() {
        var pending = stream().pending(properties.stream(), GROUP, Range.unbounded(), COUNT);
        if (pending == null || pending.isEmpty()) return true;
        RecordId[] claimable = pending.stream().filter(m -> !m.getConsumerName().equals(name))
                .filter(m -> m.getElapsedTimeSinceLastDelivery().compareTo(properties.reclaimAfter()) >= 0)
                .map(PendingMessage::getId).toArray(RecordId[]::new);
        if (claimable.length > 0) {
            log.info("Taking over {} change events of an instance that stopped", claimable.length);
            stream().claim(properties.stream(), GROUP, name, properties.reclaimAfter(), claimable);
        } else if (pending.stream().anyMatch(m -> !m.getConsumerName().equals(name))) {
            pause(Duration.ofMillis(500));
            return false;
        }
        List<MapRecord<String, String, String>> mine = stream().read(Consumer.from(GROUP, name),
                StreamReadOptions.empty().count(COUNT), StreamOffset.create(properties.stream(), ReadOffset.from("0")));
        if (mine != null && !mine.isEmpty()) apply(mine);
        return false;
    }

    private void readNew() {
        List<MapRecord<String, String, String>> unread = stream().read(Consumer.from(GROUP, name),
                StreamReadOptions.empty().count(COUNT).block(BLOCK), StreamOffset.create(properties.stream(), ReadOffset.lastConsumed()));
        if (unread != null && !unread.isEmpty()) apply(unread);
    }

    private void apply(List<MapRecord<String, String, String>> messages) {
        Map<String, Map<CdcEvent, Entry>> byChannel = new LinkedHashMap<>();
        for (MapRecord<String, String, String> message : messages) {
            String text = message.getValue() == null ? null : message.getValue().get("value");
            if (text == null || text.isBlank() || text.equals("default")) continue;   // trimmed entry or tombstone
            try {
                JsonNode value = mapper.readTree(text);
                CdcEvent event = CdcEvent.parse(value);
                byChannel.computeIfAbsent(event.channel(), c -> new IdentityHashMap<>()).put(event, new Entry(message.getId(), value));
            } catch (JacksonException | IllegalArgumentException e) {
                setAside(message, "cannot be read: " + e.getMessage());
            }
        }
        for (var channel : byChannel.entrySet()) {
            Map<CdcEvent, Entry> entries = channel.getValue();
            UUID tenant = systemWork.tenantByName(properties.channels().get(channel.getKey())).orElse(null);
            if (tenant == null) {
                messages.stream().filter(m -> entries.values().stream().anyMatch(e -> e.id().equals(m.getId())))
                        .forEach(m -> setAside(m, "nexo.cdc.channels assigns no active tenant to the channel '" + channel.getKey() + "'"));
                continue;
            }
            List<CdcEvent> events = entries.entrySet().stream()
                    .sorted(java.util.Comparator.comparingInt(e -> position(messages, e.getValue().id()))).map(Map.Entry::getKey).toList();
            TenantContext.runAs(tenant, "system:cdc", () -> processor.apply(events, (event, reason) -> {
                Entry entry = entries.get(event);
                log.warn("Change event {} of {} was not applied: {}", entry.id(), event.table(), reason);
                deadLetters.add(properties.stream(), entry.id().getValue(), entry.value(), reason);
            }));
        }
        RecordId[] done = messages.stream().map(MapRecord::getId).toArray(RecordId[]::new);
        stream().acknowledge(properties.stream(), GROUP, done);
        stream().delete(properties.stream(), done);
    }

    private static int position(List<MapRecord<String, String, String>> messages, RecordId id) {
        for (int i = 0; i < messages.size(); i++) if (messages.get(i).getId().equals(id)) return i;
        return messages.size();
    }

    /** Events that belong to no tenant are kept in a stream for the operator. */
    private void setAside(MapRecord<String, String, String> message, String reason) {
        log.error("Change event {} {}. It was moved to the stream {}:unrouted", message.getId(), reason, properties.stream());
        meters.counter("nexo.cdc.unrouted").increment();
        Map<String, String> copy = new LinkedHashMap<>(message.getValue());
        copy.put("reason", reason);
        stream().add(MapRecord.create(properties.stream() + ":unrouted", copy), XAddOptions.maxlen(10_000).approximateTrimming(true));
    }

    private StreamOperations<String, String, String> stream() {
        return redis.opsForStream();
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
