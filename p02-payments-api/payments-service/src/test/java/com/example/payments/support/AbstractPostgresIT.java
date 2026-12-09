package com.example.payments.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base class for integration tests that need a real PostgreSQL.
 *
 * <p>The container is static and started once per test JVM, so all IT classes share it (starting
 * PostgreSQL takes seconds; sharing it keeps the build fast). {@code @ServiceConnection} tells Spring Boot
 * to point the datasource at the container's random port, user and password: no URLs in test config.
 * Testcontainers' helper container (Ryuk) removes it when the JVM exits.
 */
@SpringBootTest
public abstract class AbstractPostgresIT {

    @ServiceConnection
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:17-alpine"));

    static {
        POSTGRES.start();
    }
}
