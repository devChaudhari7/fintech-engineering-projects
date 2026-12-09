package com.example.payments.events;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * The outbox relay ("payments.outbox" in application.yml). Its pause between runs (relay-every) is read
 * directly by the {@code @Scheduled} annotation of {@link OutboxRelay}.
 *
 * @param batchSize   events taken per run: a backlog drains in steps instead of one huge transaction
 * @param sendTimeout how long one run waits for Kafka's acknowledgements; an event not acknowledged by
 *                    then counts as failed and stays pending (if Kafka stores it after all, the next run sends
 *                    it again, and the consumers' de-duplication absorbs the copy)
 */
@ConfigurationProperties("payments.outbox")
public record OutboxProperties(@DefaultValue("100") int batchSize,
                               @DefaultValue("10s") Duration sendTimeout) {

    public OutboxProperties {
        if (batchSize < 1) {
            throw new IllegalArgumentException("payments.outbox.batch-size must be at least 1");
        }
    }
}
