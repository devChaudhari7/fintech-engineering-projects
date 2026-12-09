package com.example.payments.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * How hard the service tries before it gives up on a step ("payments.processing" in application.yml).
 *
 * @param bookingAttempts  tries per payment when another payment changed the same account first (an
 *                         optimistic-locking conflict). After the last one the payment waits, VALIDATED,
 *                         instead of failing
 * @param idempotencyLease how long a request may hold its idempotency key unfinished before a retry with
 *                         the same key may take over (its process is presumed dead). Must be longer than
 *                         the slowest possible request, or two requests would work on one payment
 */
@ConfigurationProperties("payments.processing")
public record ProcessingProperties(@DefaultValue("8") int bookingAttempts,
                                   @DefaultValue("30s") Duration idempotencyLease) {

    public ProcessingProperties {
        if (bookingAttempts < 1) {
            throw new IllegalArgumentException("payments.processing.booking-attempts must be at least 1");
        }
        if (idempotencyLease == null || idempotencyLease.compareTo(Duration.ofSeconds(5)) < 0) {
            throw new IllegalArgumentException("payments.processing.idempotency-lease must be at least 5s");
        }
    }
}
