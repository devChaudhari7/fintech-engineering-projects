package com.example.payments.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * The one {@link Clock} every component asks for the time. Nothing in the service calls Instant.now()
 * directly, so tests can freeze time and the measured runs can shift it (see businessClockStart).
 */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {

    private static final Logger log = LoggerFactory.getLogger(ClockConfig.class);

    @Bean
    Clock clock(PaymentsProperties properties) {
        PaymentsProperties.Execution execution = properties.execution();
        Clock system = Clock.system(execution.zone());
        if (execution.businessClockStart() == null) {
            return system;
        }
        // Clock.offset keeps time moving: one real second later, the business clock is one second later too.
        Duration shift = Duration.between(Instant.now(), execution.businessClockStart().toInstant());
        log.warn("business clock shifted by {}: the service believes it is {}", shift, execution.businessClockStart());
        return Clock.offset(system, shift);
    }
}
