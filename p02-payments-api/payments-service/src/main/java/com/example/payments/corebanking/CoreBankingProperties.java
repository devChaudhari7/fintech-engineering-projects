package com.example.payments.corebanking;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.time.Duration;

/**
 * How the service calls core banking ("payments.core-banking" in application.yml).
 *
 * <p>The time budget of one check without the breaker: (connect 1 s +) answer 2 s, back-off about 200 ms,
 * second attempt 2 s: a little over 4 s. It must stay well below the idempotency lease (30 s).
 *
 * @param circuitBreakerEnabled false only for the experiment that shows what happens without it
 * @param breakerOpenFor        how long the open breaker refuses calls before it lets 3 test calls through
 */
@ConfigurationProperties("payments.core-banking")
public record CoreBankingProperties(@DefaultValue("http://localhost:8099") URI baseUrl,
                                    @DefaultValue("1s") Duration connectTimeout,
                                    @DefaultValue("2s") Duration readTimeout,
                                    @DefaultValue("2") int maxAttempts,
                                    @DefaultValue("200ms") Duration retryBackoff,
                                    @DefaultValue("true") boolean circuitBreakerEnabled,
                                    @DefaultValue("10s") Duration breakerOpenFor) {

    public CoreBankingProperties {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("payments.core-banking.max-attempts must be at least 1");
        }
        if (readTimeout.isZero() || readTimeout.isNegative() || connectTimeout.isZero() || connectTimeout.isNegative()) {
            throw new IllegalArgumentException("payments.core-banking timeouts must be positive: a call without "
                    + "a timeout can hold a request thread forever");
        }
    }
}
