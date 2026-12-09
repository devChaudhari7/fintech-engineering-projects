package com.example.payments.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Currency;
import java.util.List;
import java.util.Objects;

/**
 * Business settings from application.yml (prefix {@code payments}). A record, so the values are
 * immutable after startup and Spring checks their types while binding.
 *
 * @param supportedCurrencies ISO 4217 codes this service accepts
 * @param execution           when payments are executed
 */
@ConfigurationProperties(prefix = "payments")
public record PaymentsProperties(List<String> supportedCurrencies, Execution execution) {

    public PaymentsProperties {
        Objects.requireNonNull(supportedCurrencies, "payments.supported-currencies must be set");
        supportedCurrencies = List.copyOf(supportedCurrencies);
        for (String code : supportedCurrencies) {
            // Fail at startup, not on the first payment: a typo here ("EURO") must stop the service.
            if (Currency.getInstance(code).getDefaultFractionDigits() < 0) {
                throw new IllegalArgumentException(code + " has no minor units (not a real currency) and cannot be supported");
            }
        }
        Objects.requireNonNull(execution, "payments.execution must be set");
    }

    /**
     * @param zone               the bank's time zone: cut-off and "today" are judged here, not in UTC
     * @param cutOff             payments received at or after this time move to the next business day
     * @param maxDaysAhead       how far in the future a requested execution date may be
     * @param businessClockStart optional: start the service's clock at this moment instead of now (it then
     *                           runs forward normally). Used by the measured runs, so that "a weekday at
     *                           09:00, before the cut-off" does not depend on when they are started.
     */
    public record Execution(ZoneId zone, LocalTime cutOff, int maxDaysAhead, OffsetDateTime businessClockStart) {

        public Execution {
            Objects.requireNonNull(zone, "payments.execution.zone must be set");
            Objects.requireNonNull(cutOff, "payments.execution.cut-off must be set");
            if (maxDaysAhead < 0) {
                throw new IllegalArgumentException("payments.execution.max-days-ahead must not be negative");
            }
        }
    }
}
