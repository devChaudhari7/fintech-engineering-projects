package com.example.payments.events;

import com.example.payments.domain.Payment;
import com.example.payments.validation.Iban;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Published once per payment, when the service has received and stored it (status RECEIVED), before
 * core banking is asked: a payment rejected a moment later still had this event. What happens to the payment
 * afterwards would be other events (PaymentBooked, PaymentRejected), which this project does not publish.
 *
 * <p>This JSON shape is a contract with every consumer, version 1: fields may be added later, but none
 * removed or renamed (that would be version 2, on a new topic). Consumers therefore ignore fields they do
 * not know.
 *
 * <p>Account numbers are masked: the consumers of this topic count and report, and none of them needs a
 * full IBAN. Data that is not sent cannot leak from a consumer's logs or database.
 *
 * @param eventId       unique per event; consumers de-duplicate on it
 * @param amount        decimal as text, like the API ("125.50"), so no consumer reads it as a binary float
 * @param correlationId of the HTTP request that created the payment: lets a consumer's logs join the story
 */
public record PaymentCreated(UUID eventId,
                             String eventType,
                             int schemaVersion,
                             Instant occurredAt,
                             UUID paymentId,
                             String clientId,
                             String amount,
                             String currency,
                             LocalDate executionDate,
                             String debtorIban,
                             String creditorIban,
                             String correlationId) {

    public static final String TYPE = "PaymentCreated";
    public static final int SCHEMA_VERSION = 1;

    public static PaymentCreated of(Payment payment, UUID eventId, Instant now) {
        return new PaymentCreated(eventId, TYPE, SCHEMA_VERSION, now, payment.getId(), payment.getClientId(),
                payment.money().amount().toPlainString(), payment.getCurrency(), payment.getExecutionDate(),
                Iban.mask(payment.getDebtorIban()), Iban.mask(payment.getCreditorIban()), payment.getCorrelationId());
    }
}
