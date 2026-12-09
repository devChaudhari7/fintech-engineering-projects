package com.example.payments.events;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The event topics ("payments.events" in application.yml).
 *
 * @param partitions        how many consumers of one group can work in parallel; events with the same key
 *                          (one payment) always go to the same partition, so they stay in order
 * @param replicationFactor copies of each partition; 1 is only acceptable with a single local broker
 */
@ConfigurationProperties("payments.events")
public record EventsProperties(@DefaultValue("payments.payment-created") String paymentCreatedTopic,
                               @DefaultValue("3") int partitions,
                               @DefaultValue("1") short replicationFactor) {

    /** Where a message goes when the consumer cannot handle it (a "dead letter"), for a person to look at. */
    public String deadLetterTopic() {
        return paymentCreatedTopic + ".DLT";
    }
}
