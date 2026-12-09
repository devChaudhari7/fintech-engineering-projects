package com.example.payments.api;

import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.validation.Iban;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * What the API returns for a payment.
 *
 * <p>IBANs come back masked ("FR76****0115"). The client already knows the full numbers, and responses
 * get copied into logs, tickets and (for idempotent replays) the idempotency table; a masked number is
 * enough to recognise the account and useless to anyone who finds it there.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentResponse(
        UUID paymentId,
        PaymentStatus status,
        String statusReason,
        Amount instructedAmount,
        String debtorIban,
        String creditorIban,
        LocalDate requestedExecutionDate,
        LocalDate executionDate,
        Instant createdAt,
        Instant updatedAt) {

    /** The amount as a string, like in the request: "125.50", never a JSON number. */
    public record Amount(String value, String currency) {
    }

    public static PaymentResponse from(Payment payment) {
        return new PaymentResponse(
                payment.getId(),
                payment.getStatus(),
                payment.getStatusReason(),
                new Amount(payment.money().amount().toPlainString(), payment.getCurrency()),
                Iban.mask(payment.getDebtorIban()),
                Iban.mask(payment.getCreditorIban()),
                payment.getRequestedExecutionDate(),
                payment.getExecutionDate(),
                payment.getCreatedAt(),
                payment.getUpdatedAt());
    }
}
