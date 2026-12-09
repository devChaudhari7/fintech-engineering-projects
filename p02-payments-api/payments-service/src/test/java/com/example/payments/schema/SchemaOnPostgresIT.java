package com.example.payments.schema;

import com.example.payments.support.AbstractIntegrationIT;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** The same schema checks on real PostgreSQL 17. {@code @Transactional} rolls each test back. */
@Transactional
class SchemaOnPostgresIT extends AbstractIntegrationIT implements SchemaConstraintsContract {

    @Autowired
    JdbcTemplate jdbc;

    @Override
    public JdbcTemplate jdbc() {
        return jdbc;
    }
}
