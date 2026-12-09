package com.example.payments.events;

import com.example.payments.domain.Payment;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Writes events into the outbox table instead of sending them to Kafka directly.
 *
 * <p>Why not send to Kafka from the request? Two systems cannot share one transaction. Store first, then
 * send: a crash in between loses the event. Send first, then store: a failed commit leaves an event about a
 * payment that does not exist. The outbox row is written in the payment's own database transaction, so the
 * two are committed together; the relay sends it afterwards, and keeps trying until Kafka has it.
 */
@Component
public class OutboxWriter {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final EventsProperties events;

    public OutboxWriter(JdbcTemplate jdbc, ObjectMapper json, EventsProperties events) {
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
    }

    /**
     * MANDATORY: called outside a transaction this throws instead of committing an event on its own, which
     * would break the "payment and event together" promise.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID paymentCreated(Payment payment, Instant now) {
        UUID eventId = UUID.randomUUID();
        String payload;
        try {
            payload = json.writeValueAsString(PaymentCreated.of(payment, eventId, now));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot write the PaymentCreated event as JSON", e);
        }
        jdbc.update("""
                        INSERT INTO outbox_event (id, aggregate_id, event_type, topic, payload, created_at)
                        VALUES (?, ?, ?, ?, ?, ?)""",
                eventId, payment.getId(), PaymentCreated.TYPE, events.paymentCreatedTopic(), payload,
                OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
        return eventId;
    }
}
