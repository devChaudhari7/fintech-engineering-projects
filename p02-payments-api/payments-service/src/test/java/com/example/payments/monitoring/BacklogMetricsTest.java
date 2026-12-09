package com.example.payments.monitoring;

import com.example.payments.support.MutableClock;
import com.example.payments.support.TestData;
import com.example.payments.validation.CutOffPolicy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The backlog gauges on H2, with rows written straight into the tables. This class has its own in-memory
 * database ("backlog-metrics" instead of "payments"): the gauges count every row in the tables, so rows
 * left by other test classes would change the numbers.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:backlog-metrics;MODE=PostgreSQL;"
        + "DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1")
@ActiveProfiles("h2")
@ExtendWith(OutputCaptureExtension.class)
class BacklogMetricsTest {

    /** 10:00 in Paris, before the 16:00 cut-off: "today" is 9 December. */
    static final Instant NOW = Instant.parse("2026-12-09T09:00:00Z");
    static final LocalDate TODAY = LocalDate.of(2026, 12, 9);

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClock {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(NOW, ZoneId.of("Europe/Paris"));
        }
    }

    @Autowired
    BacklogMetrics backlog;
    @Autowired
    MeterRegistry meters;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MutableClock clock;
    @Autowired
    DataSource dataSource;
    @Autowired
    CutOffPolicy cutOff;

    @BeforeEach
    void emptyTables() {
        clock.set(NOW);
        jdbc.update("DELETE FROM outbox_event");
        jdbc.update("DELETE FROM payment");
    }

    @Test
    void anEmptyDatabaseHasNoBacklog() {
        backlog.refresh();

        assertThat(gauge("payments.waiting")).isZero();
        assertThat(age("payments.waiting.oldest.age")).isZero();
        assertThat(gauge("payments.outbox.pending")).isZero();
        assertThat(age("payments.outbox.oldest.age")).isZero();
    }

    @Test
    void countsOnlyThePaymentsThatShouldBeMoving() {
        insertPayment("RECEIVED", TODAY, NOW.minus(Duration.ofMinutes(20)));            // core banking has not answered
        insertPayment("RECEIVED", TODAY.plusDays(3), NOW.minus(Duration.ofMinutes(1)));  // the check is due at once, whatever the date
        insertPayment("VALIDATED", TODAY, NOW.minus(Duration.ofMinutes(5)));             // due today, not booked
        insertPayment("VALIDATED", TODAY.plusDays(1), NOW.minus(Duration.ofHours(2)));   // early: waits for its date, normal
        insertPayment("BOOKED", TODAY, NOW.minus(Duration.ofHours(3)));                  // done
        insertPayment("REJECTED", TODAY, NOW.minus(Duration.ofHours(4)));                // done

        backlog.refresh();
        assertThat(gauge("payments.waiting")).isEqualTo(3);
        assertThat(age("payments.waiting.oldest.age")).isEqualTo(20 * 60);

        // Nothing moved for another minute: the oldest is a minute older. This is what the alert watches.
        clock.advance(Duration.ofMinutes(1));
        backlog.refresh();
        assertThat(age("payments.waiting.oldest.age")).isEqualTo(21 * 60);
    }

    @Test
    void anEarlyPaymentStartsCountingWhenItsExecutionDateComes() {
        insertPayment("VALIDATED", TODAY.plusDays(1), NOW);
        backlog.refresh();
        assertThat(gauge("payments.waiting")).isZero();

        clock.set(Instant.parse("2026-12-09T23:00:00Z")); // midnight in Paris: 10 December has begun
        backlog.refresh();
        assertThat(gauge("payments.waiting")).isEqualTo(1);
        // The age counts from when the payment was received (14 h ago), not from midnight. The catch-up job
        // books it within seconds, and the alert ignores so short a jump (see infra/prometheus/alerts.test.yml).
        assertThat(age("payments.waiting.oldest.age")).isEqualTo(14 * 3600);
    }

    @Test
    void theOutboxBacklogIsTheEventsKafkaHasNotAcknowledged() {
        insertEvent(NOW.minusSeconds(90), null);
        insertEvent(NOW.minusSeconds(30), null);
        insertEvent(NOW.minus(Duration.ofMinutes(10)), NOW.minus(Duration.ofMinutes(10))); // published long ago

        backlog.refresh();

        assertThat(gauge("payments.outbox.pending")).isEqualTo(2);
        assertThat(age("payments.outbox.oldest.age")).isEqualTo(90);
    }

    @Test
    void whenTheDatabaseCannotBeReadTheGaugesSayUnknownUntilItAnswersAgain(CapturedOutput output)
            throws SQLException {
        SQLException refused = new SQLException("Connection refused");
        DataSource flaky = mock(DataSource.class);
        when(flaky.getConnection()).thenThrow(refused).thenThrow(refused).thenAnswer(call -> dataSource.getConnection());
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        BacklogMetrics metrics = new BacklogMetrics(flaky, cutOff, clock, registry);
        insertEvent(NOW.minusSeconds(5), null);

        // Not read yet: unknown, not 0 (0 would claim "no backlog").
        assertThat(registry.get("payments.outbox.pending").gauge().value()).isNaN();

        metrics.refresh(); // no database
        metrics.refresh(); // still none
        assertThat(registry.get("payments.waiting").gauge().value()).isNaN();
        assertThat(registry.get("payments.waiting.oldest.age").timeGauge().value(TimeUnit.SECONDS)).isNaN();
        assertThat(registry.get("payments.outbox.pending").gauge().value()).isNaN();
        assertThat(output.getAll().split("cannot read the database", -1)).hasSize(2); // logged once, not per try

        metrics.refresh(); // back
        assertThat(registry.get("payments.outbox.pending").gauge().value()).isEqualTo(1);
        assertThat(registry.get("payments.outbox.oldest.age").timeGauge().value(TimeUnit.SECONDS)).isEqualTo(5);
        assertThat(output.getAll()).contains("the database answers again");
    }

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    private double age(String name) {
        return meters.get(name).timeGauge().value(TimeUnit.SECONDS);
    }

    private void insertPayment(String status, LocalDate executionDate, Instant received) {
        jdbc.update("""
                        INSERT INTO payment (id, client_id, status, debtor_name, debtor_iban, debtor_bic, creditor_name,
                            creditor_iban, creditor_bic, amount, currency, remittance_information,
                            requested_execution_date, execution_date, version, created_at, updated_at)
                        VALUES (?, 'backlog-test', ?, 'Alice Martin', ?, ?, 'Bob Schmidt', ?, ?, 1.00, 'EUR',
                            'backlog test', ?, ?, 0, ?, ?)""",
                UUID.randomUUID(), status, TestData.DEBTOR_IBAN, TestData.DEBTOR_BIC, TestData.CREDITOR_IBAN,
                TestData.CREDITOR_BIC, executionDate, executionDate, utc(received), utc(received));
    }

    private void insertEvent(Instant written, Instant published) {
        jdbc.update("""
                        INSERT INTO outbox_event (id, aggregate_id, event_type, topic, payload, created_at,
                            published_at, attempts)
                        VALUES (?, ?, 'PaymentCreated', 'payments.payment-created', '{}', ?, ?, 0)""",
                UUID.randomUUID(), UUID.randomUUID(), utc(written), published == null ? null : utc(published));
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
