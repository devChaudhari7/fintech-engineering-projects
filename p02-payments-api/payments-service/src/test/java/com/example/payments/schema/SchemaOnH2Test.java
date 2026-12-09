package com.example.payments.schema;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * The schema checks on H2. {@code @DataJpaTest} starts only the persistence layer (datasource, Flyway,
 * JPA) and rolls back after each test. {@code replace = NONE} keeps OUR H2 settings (PostgreSQL mode)
 * instead of Spring's default embedded database.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("h2")
class SchemaOnH2Test implements SchemaConstraintsContract {

    @Autowired
    JdbcTemplate jdbc;

    @Override
    public JdbcTemplate jdbc() {
        return jdbc;
    }
}
