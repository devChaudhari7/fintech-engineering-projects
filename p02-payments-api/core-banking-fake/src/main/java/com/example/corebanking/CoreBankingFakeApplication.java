package com.example.corebanking;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * A stand-in for the bank's core banking system, the system of record for customer accounts.
 *
 * <p>The payments service asks it one question before it accepts a payment for booking: "is this debtor
 * account open?". What makes it useful is that it can be made slow or unreliable while it runs
 * ({@code PUT /admin/chaos}), which is how the circuit-breaker experiment reproduces an outage.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class CoreBankingFakeApplication {

    public static void main(String[] args) {
        SpringApplication.run(CoreBankingFakeApplication.class, args);
    }
}
