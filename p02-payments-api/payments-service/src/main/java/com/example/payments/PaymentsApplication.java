package com.example.payments;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Profiles;

/**
 * The payments API. Spring Boot starts an embedded Tomcat, connects to PostgreSQL, applies the Flyway
 * migrations, and wires every {@code @Component} found under this package.
 *
 * <p>Started with the profile "eod", the same jar runs the end-of-day job once, without a web server,
 * and exits with the job's exit code (see EndOfDayRunner).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class PaymentsApplication {

    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(PaymentsApplication.class, args);
        if (context.getEnvironment().acceptsProfiles(Profiles.of("eod"))) {
            // SpringApplication.exit closes the context and asks every ExitCodeGenerator for its code.
            System.exit(SpringApplication.exit(context));
        }
    }
}
