package com.example.payments.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;

/**
 * Base class for integration tests: a real PostgreSQL and a real Kafka, in Docker.
 *
 * <p>The containers are static and started once per test JVM, in parallel, so all IT classes share them
 * (each takes seconds to start; sharing them keeps the build fast). {@code @ServiceConnection} tells Spring
 * Boot to point the datasource at PostgreSQL's random port, user and password: no URLs in test config.
 * Testcontainers' helper container (Ryuk) removes both when the JVM exits.
 *
 * <p>Every IT trusts the local {@link TestIssuer} instead of Keycloak, and runs on a fixed business
 * morning, so payments are booked at whatever hour or day the build runs.
 */
@SpringBootTest
public abstract class AbstractIntegrationIT {

    /** Wednesday 9 December 2026, 10:00 in Paris: a business day, before the 16:00 cut-off. */
    public static final String BUSINESS_MORNING = "2026-12-09T10:00:00+01:00";

    @ServiceConnection
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:17-alpine"));

    /** One Kafka broker in KRaft mode (no ZooKeeper), the same image as docker-compose.yml. */
    protected static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.1.1"));

    static {
        Startables.deepStart(POSTGRES, KAFKA).join();
    }

    @DynamicPropertySource
    static void commonSettings(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> TestIssuer.ISSUER);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", TestIssuer.shared()::jwkSetUri);
        registry.add("payments.execution.business-clock-start", () -> BUSINESS_MORNING);
        // The real client, over HTTP, against a stub core banking that says every account is OPEN.
        registry.add("payments.core-banking.base-url", StubCoreBanking.shared()::baseUrl);
        // No background job may change balances while a test counts them; tests run jobs by hand.
        registry.add("payments.scheduling.enabled", () -> "false");
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        // Every cached test context would otherwise run its own consumer in the same group, and take
        // partitions (and events) away from the test that is checking them. EventsIT starts the one it needs.
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
    }
}
