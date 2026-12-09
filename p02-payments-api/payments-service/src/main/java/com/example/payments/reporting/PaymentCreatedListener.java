package com.example.payments.reporting;

import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.events.PaymentCreated;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * A downstream consumer of PaymentCreated events: it keeps the daily totals up to date.
 *
 * <p>It runs inside the payments service only to keep the demo small; it uses nothing of the service but
 * the event, as a separate reporting service would. Its consumer group has its own read position in the
 * topic, so adding another consumer group later (fraud checks, notifications) changes nothing here.
 */
@Component
public class PaymentCreatedListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentCreatedListener.class);

    private final DailyTotals totals;
    private final Clock clock;
    // Tolerant reader: the API refuses unknown JSON fields, but an event consumer must accept fields added
    // to the event after it was written, or every new field would break every consumer.
    private final ObjectReader reader;
    private final Counter counted;
    private final Counter duplicates;

    public PaymentCreatedListener(DailyTotals totals, Clock clock, ObjectMapper json, MeterRegistry meters) {
        this.totals = totals;
        this.clock = clock;
        this.reader = json.readerFor(PaymentCreated.class).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        this.counted = Counter.builder("payments.events.consumed").tag("result", "counted")
                .description("PaymentCreated events handled by the daily-totals consumer").register(meters);
        this.duplicates = Counter.builder("payments.events.consumed").tag("result", "duplicate")
                .description("PaymentCreated events handled by the daily-totals consumer").register(meters);
    }

    /** Throws for a message that is not a PaymentCreated: the error handler sends it to the dead-letter topic. */
    @KafkaListener(id = "daily-totals", groupId = "payments-reporting",
            topics = "${payments.events.payment-created-topic:payments.payment-created}")
    public void onPaymentCreated(ConsumerRecord<String, String> message) throws JsonProcessingException {
        PaymentCreated event = reader.readValue(message.value());
        if (!PaymentCreated.TYPE.equals(event.eventType()) || event.eventId() == null || event.amount() == null
                || event.currency() == null || event.executionDate() == null) {
            throw new IllegalArgumentException("not a complete PaymentCreated event (eventType, eventId, amount,"
                    + " currency and executionDate are required)");
        }
        // The correlation id of the request that created the payment: one log search spans both sides.
        if (event.correlationId() != null) {
            MDC.put(CorrelationIdFilter.MDC_KEY, event.correlationId());
        }
        try {
            if (totals.count(event, clock.instant())) {
                counted.increment();
                log.debug("payment {} counted in the totals of {} {}", event.paymentId(), event.executionDate(),
                        event.currency());
            } else {
                duplicates.increment();
                log.info("event {} (payment {}) was delivered again and ignored: it is already counted",
                        event.eventId(), event.paymentId());
            }
        } finally {
            MDC.remove(CorrelationIdFilter.MDC_KEY);
        }
    }
}
