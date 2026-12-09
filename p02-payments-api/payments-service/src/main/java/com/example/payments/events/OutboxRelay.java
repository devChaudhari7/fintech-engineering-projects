package com.example.payments.events;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends the outbox to Kafka: takes unpublished events oldest first, sends them, and marks each one
 * published once Kafka has acknowledged it. An event whose send fails stays unpublished and is tried
 * again on the next run (every 500 ms), so nothing is lost while Kafka is down.
 *
 * <p>Delivery is "at least once": if the service stops after Kafka acknowledged an event but before the
 * mark was committed, the event is sent again after the restart. Consumers de-duplicate by event id.
 *
 * <p>{@code FOR UPDATE SKIP LOCKED} locks the rows this run is sending, and makes a second server's relay
 * skip them instead of waiting or sending them too.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private static final String PENDING = """
            SELECT id, aggregate_id, event_type, topic, payload
            FROM outbox_event
            WHERE published_at IS NULL
            ORDER BY created_at
            LIMIT ?
            FOR UPDATE SKIP LOCKED""";

    private static final RowMapper<PendingEvent> ROW = (rs, n) -> new PendingEvent(
            rs.getObject("id", UUID.class), rs.getObject("aggregate_id", UUID.class),
            rs.getString("event_type"), rs.getString("topic"), rs.getString("payload"));

    /** Kafka message headers: a consumer can trace or skip a message without parsing its body. */
    public static final String EVENT_ID_HEADER = "eventId";
    public static final String EVENT_TYPE_HEADER = "eventType";

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final OutboxProperties settings;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Counter published;
    private final Counter failed;

    public OutboxRelay(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, OutboxProperties settings,
                       Clock clock, PlatformTransactionManager transactions, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.settings = settings;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        this.published = Counter.builder("payments.outbox.published")
                .description("Outbox events acknowledged by Kafka").register(meters);
        this.failed = Counter.builder("payments.outbox.publish.failures")
                .description("Outbox events whose send failed; they stay pending and are retried").register(meters);
    }

    @Scheduled(fixedDelayString = "${payments.outbox.relay-every:500ms}")
    public void scheduledRun() {
        publishPending();
    }

    /** One run: returns how many events Kafka acknowledged. */
    public int publishPending() {
        Integer count = tx.execute(status -> publish(jdbc.query(PENDING, ROW, settings.batchSize())));
        return count == null ? 0 : count;
    }

    private int publish(List<PendingEvent> batch) {
        // Send all first, then wait: the producer groups the messages into a few network requests.
        List<CompletableFuture<SendResult<String, String>>> sends = new ArrayList<>();
        for (PendingEvent event : batch) {
            CompletableFuture<SendResult<String, String>> send = send(event);
            sends.add(send);
            if (send.isCompletedExceptionally()) {
                break; // failed before leaving (Kafka unreachable for 5 s): the rest would wait 5 s each too
            }
        }
        int ok = 0;
        String firstError = null;
        // One deadline for the whole run, not one per event: a run never waits longer than send-timeout.
        long deadline = System.nanoTime() + settings.sendTimeout().toNanos();
        for (int i = 0; i < sends.size(); i++) {
            PendingEvent event = batch.get(i);
            try {
                sends.get(i).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                jdbc.update("""
                                UPDATE outbox_event SET published_at = ?, attempts = attempts + 1, last_error = NULL
                                WHERE id = ?""",
                        OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), event.id());
                ok++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // the service is stopping: leave the rest pending
                String error = markFailed(event, e);
                firstError = firstError == null ? error : firstError;
                break;
            } catch (ExecutionException | TimeoutException e) {
                Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                String error = markFailed(event, cause);
                firstError = firstError == null ? error : firstError;
            }
        }
        published.increment(ok);
        if (firstError != null) {
            log.warn("outbox relay: {} of {} event(s) published, the rest stay pending and are retried: {}",
                    ok, batch.size(), firstError);
        } else if (ok > 0) {
            log.debug("outbox relay: {} event(s) published", ok);
        }
        return ok;
    }

    private CompletableFuture<SendResult<String, String>> send(PendingEvent event) {
        // Key = payment id: all events of one payment go to the same partition, so they stay in order.
        ProducerRecord<String, String> record =
                new ProducerRecord<>(event.topic(), event.aggregateId().toString(), event.payload());
        record.headers().add(EVENT_ID_HEADER, event.id().toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add(EVENT_TYPE_HEADER, event.type().getBytes(StandardCharsets.UTF_8));
        try {
            return kafka.send(record);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Counts the failed attempt on the row (it stays pending) and returns a short description. */
    private String markFailed(PendingEvent event, Throwable cause) {
        failed.increment();
        String error = cause.getClass().getSimpleName() + ": " + cause.getMessage();
        if (error.length() > 500) {
            error = error.substring(0, 500);
        }
        jdbc.update("UPDATE outbox_event SET attempts = attempts + 1, last_error = ? WHERE id = ?", error, event.id());
        return error;
    }

    private record PendingEvent(UUID id, UUID aggregateId, String type, String topic, String payload) {
    }
}
