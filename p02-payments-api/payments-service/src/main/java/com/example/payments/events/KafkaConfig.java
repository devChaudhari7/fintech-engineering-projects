package com.example.payments.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Topics and what the consumers do with a message they cannot handle.
 *
 * <p>Spring Kafka creates the topics at startup (KafkaAdmin) when they do not exist yet; the broker itself
 * is told not to create topics on first use, so a typo in a topic name fails loudly instead of quietly
 * creating a new, empty topic.
 */
@Configuration(proxyBeanMethods = false)
class KafkaConfig {

    @Bean
    NewTopic paymentCreatedTopic(EventsProperties events) {
        return TopicBuilder.name(events.paymentCreatedTopic())
                .partitions(events.partitions()).replicas(events.replicationFactor()).build();
    }

    /** Same partition count: a dead letter keeps the partition number of the message it came from. */
    @Bean
    NewTopic paymentCreatedDeadLetterTopic(EventsProperties events) {
        return TopicBuilder.name(events.deadLetterTopic())
                .partitions(events.partitions()).replicas(events.replicationFactor()).build();
    }

    /**
     * A message that fails is retried twice, half a second apart (a database hiccup passes), then moved to
     * the dead-letter topic so that it does not block the messages behind it: a "poison message" would
     * otherwise be retried forever and stop the whole partition. A message that is not valid JSON, or not
     * a complete event (IllegalArgumentException), goes there at once: retrying cannot fix it. Spring Boot
     * gives this handler to every listener.
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka) {
        DeadLetterPublishingRecoverer toDeadLetters = new DeadLetterPublishingRecoverer(kafka,
                (record, error) -> new TopicPartition(record.topic() + ".DLT", record.partition()));
        DefaultErrorHandler handler = new DefaultErrorHandler(toDeadLetters, new FixedBackOff(500L, 2));
        handler.addNotRetryableExceptions(JsonProcessingException.class, IllegalArgumentException.class);
        return handler;
    }
}
