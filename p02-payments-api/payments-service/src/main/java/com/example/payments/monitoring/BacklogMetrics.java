package com.example.payments.monitoring;

import com.example.payments.validation.CutOffPolicy;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.concurrent.TimeUnit;

/**
 * Two backlogs that only the database can see, published as gauges for Prometheus:
 * <ul>
 *   <li>payments that should be moving but are not: still RECEIVED (core banking has not answered yet),
 *       or VALIDATED and due (not booked yet). These are exactly what the catch-up job looks for;</li>
 *   <li>PaymentCreated events in the outbox that Kafka has not acknowledged yet.</li>
 * </ul>
 * For each: how many, and how long the oldest one has waited. "How many" tells how big a problem is;
 * "how old" tells whether anything moves at all, and that is what the 3 a.m. alert asks
 * (infra/prometheus/alerts.yml, PaymentsStuck).
 *
 * <p>The queries run on the scheduler every 10 s, never while Prometheus scrapes: a slow or unreachable
 * database must not make the metrics endpoint slow, or Prometheus would lose all the other metrics too, at
 * the very moment someone needs them. When the database cannot be read, the gauges say NaN ("unknown")
 * instead of repeating old numbers that look healthy.
 *
 * <p>Every instance of the service reports the same numbers (they come from the shared database), so the
 * dashboard and the alerts take the maximum over instances, never the sum.
 */
@Component
public class BacklogMetrics {

    private static final Logger log = LoggerFactory.getLogger(BacklogMetrics.class);

    // The catch-up job's work list (PaymentRepository.findWaiting) without its "untouched for 30 s" part.
    // A VALIDATED payment whose execution date is still ahead is not waiting: it is early, which is normal.
    private static final String WAITING_PAYMENTS = """
            SELECT count(*) AS how_many, min(created_at) AS oldest
            FROM payment
            WHERE status = 'RECEIVED' OR (status = 'VALIDATED' AND execution_date <= ?)""";

    private static final String UNPUBLISHED_EVENTS = """
            SELECT count(*) AS how_many, min(created_at) AS oldest
            FROM outbox_event
            WHERE published_at IS NULL""";

    private final JdbcTemplate jdbc;
    private final CutOffPolicy cutOff;
    private final Clock clock;

    // volatile: written by the scheduler thread, read by the thread that answers Prometheus.
    private volatile Backlog payments = Backlog.UNKNOWN;
    private volatile Backlog outbox = Backlog.UNKNOWN;
    // Only refresh() touches it, and only one refresh runs at a time (fixed delay).
    private boolean failing;

    public BacklogMetrics(DataSource dataSource, CutOffPolicy cutOff, Clock clock, MeterRegistry meters) {
        // Its own JdbcTemplate, so this timeout applies to these two queries only: a stuck query gives up
        // after 5 s instead of holding a scheduler thread for as long as the database hangs.
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(5);
        this.cutOff = cutOff;
        this.clock = clock;

        Gauge.builder("payments.waiting", this, m -> m.payments.count())
                .description("Payments that should be moving but are not: RECEIVED, or VALIDATED and due")
                .register(meters);
        TimeGauge.builder("payments.waiting.oldest.age", this, TimeUnit.SECONDS, m -> m.payments.oldestAgeSeconds())
                .description("How long ago the oldest of those payments was received")
                .register(meters);
        Gauge.builder("payments.outbox.pending", this, m -> m.outbox.count())
                .description("PaymentCreated events in the outbox that Kafka has not acknowledged yet")
                .register(meters);
        TimeGauge.builder("payments.outbox.oldest.age", this, TimeUnit.SECONDS, m -> m.outbox.oldestAgeSeconds())
                .description("How long ago the oldest unpublished event was written")
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${payments.monitoring.refresh-every:10s}")
    public void scheduledRefresh() {
        refresh();
    }

    /** Reads both backlogs now. The scheduler calls it every 10 s; tests call it directly. */
    public void refresh() {
        Instant now = clock.instant();
        try {
            payments = read(WAITING_PAYMENTS, now, cutOff.today(now));
            outbox = read(UNPUBLISHED_EVENTS, now);
            if (failing) {
                log.info("backlog metrics: the database answers again");
                failing = false;
            }
        } catch (DataAccessException e) {
            payments = Backlog.UNKNOWN;
            outbox = Backlog.UNKNOWN;
            if (!failing) { // once per outage, not every 10 s: the logs are needed for the outage itself
                log.warn("backlog metrics: cannot read the database ({}); the gauges say NaN until it answers",
                        e.getMessage());
                failing = true;
            }
        }
    }

    private Backlog read(String sql, Instant now, Object... args) {
        return jdbc.queryForObject(sql, (rs, row) -> {
            OffsetDateTime oldest = rs.getObject("oldest", OffsetDateTime.class);
            // max(0, ...): a row written by a clock a little ahead must not give a negative age.
            double age = oldest == null ? 0 : Math.max(0, Duration.between(oldest.toInstant(), now).toMillis() / 1000.0);
            return new Backlog(rs.getLong("how_many"), age);
        }, args);
    }

    /** What the gauges report. NaN in both fields means "could not be read". */
    record Backlog(double count, double oldestAgeSeconds) {
        static final Backlog UNKNOWN = new Backlog(Double.NaN, Double.NaN);
    }
}
