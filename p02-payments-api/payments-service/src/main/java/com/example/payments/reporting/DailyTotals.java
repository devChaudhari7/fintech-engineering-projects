package com.example.payments.reporting;

import com.example.payments.events.PaymentCreated;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * The reporting read model: how many payments were received, and for how much money, per execution date
 * and currency.
 *
 * <p>It is built from events, and Kafka may deliver an event more than once. Counting is not idempotent
 * (count + 1 twice is + 2), so each event id is remembered in processed_event, in the same transaction as
 * the count. A second delivery finds its id already there and changes nothing.
 */
@Component
public class DailyTotals {

    /** This consumer's name in processed_event: another consumer of the same events keeps its own memory. */
    static final String CONSUMER = "daily-totals";

    private final JdbcTemplate jdbc;

    public DailyTotals(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Counts the payment once. Returns false, and changes nothing, if this event was already counted. */
    @Transactional
    public boolean count(PaymentCreated event, Instant now) {
        OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        // ON CONFLICT DO NOTHING: a duplicate inserts no row (and raises no error that would abort the
        // transaction). If two deliveries race, the database makes the second wait for the first.
        int firstTime = jdbc.update("""
                INSERT INTO processed_event (consumer, event_id, processed_at) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING""", CONSUMER, event.eventId(), at);
        if (firstTime == 0) {
            return false;
        }
        BigDecimal amount = new BigDecimal(event.amount());
        int updated = jdbc.update("""
                        UPDATE payment_daily_totals
                        SET payment_count = payment_count + 1, total_amount = total_amount + ?, updated_at = ?
                        WHERE execution_date = ? AND currency = ?""",
                amount, at, event.executionDate(), event.currency());
        if (updated == 0) {
            // First payment for this date and currency. If another consumer inserts the same row at the same
            // moment, this INSERT fails, the transaction rolls back (the event id too), and the retry updates.
            jdbc.update("""
                            INSERT INTO payment_daily_totals
                                (execution_date, currency, payment_count, total_amount, updated_at)
                            VALUES (?, ?, 1, ?, ?)""",
                    event.executionDate(), event.currency(), amount, at);
        }
        return true;
    }
}
