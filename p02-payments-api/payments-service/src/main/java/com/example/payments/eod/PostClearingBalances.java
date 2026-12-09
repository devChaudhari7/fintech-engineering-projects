package com.example.payments.eod;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.StepContribution;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.repeat.RepeatStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * Step 2 of the end of day: posts the clearing accounts' balances.
 *
 * <p>Every outgoing payment credits the clearing account of its currency. Updating that one balance row
 * per payment would make every payment wait for the previous one (a "hot account"), so bookings only
 * write ledger entries for it, and this step sets the balance from them once a day.
 *
 * <p>The balance is the sum of all the account's entries, not "yesterday + today": running the step again
 * gives the same result, whatever happened to earlier runs. (It assumes clearing accounts open at zero,
 * as DemoData creates them. At bank scale one would add today's movement to a stored daily snapshot.)
 */
class PostClearingBalances implements Tasklet {

    private static final Logger log = LoggerFactory.getLogger(PostClearingBalances.class);

    private final JdbcTemplate jdbc;
    private final ZoneId zone;
    private final Clock clock;

    PostClearingBalances(JdbcTemplate jdbc, ZoneId zone, Clock clock) {
        this.jdbc = jdbc;
        this.zone = zone;
        this.clock = clock;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext context) {
        LocalDate businessDate =
                (LocalDate) context.getStepContext().getJobParameters().get(EndOfDayJobConfig.BUSINESS_DATE);
        // The business day in the bank's time zone, as UTC instants: [00:00 that day, 00:00 the next day).
        OffsetDateTime from = utc(businessDate.atStartOfDay(zone).toInstant());
        OffsetDateTime to = utc(businessDate.plusDays(1).atStartOfDay(zone).toInstant());
        List<Map<String, Object>> clearingAccounts = jdbc.queryForList(
                "SELECT id, account_number, currency FROM account WHERE kind = 'CLEARING' ORDER BY id");
        for (Map<String, Object> account : clearingAccounts) {
            Object id = account.get("id");
            BigDecimal movedThatDay = jdbc.queryForObject("""
                            SELECT COALESCE(SUM(amount), 0) FROM ledger_entry
                            WHERE account_id = ? AND posted_at >= ? AND posted_at < ?""",
                    BigDecimal.class, id, from, to);
            BigDecimal balance = jdbc.queryForObject(
                    "SELECT COALESCE(SUM(amount), 0) FROM ledger_entry WHERE account_id = ?", BigDecimal.class, id);
            // version + 1: the account row follows the optimistic-locking rule like every other update.
            jdbc.update("UPDATE account SET balance = ?, version = version + 1, updated_at = ? WHERE id = ?",
                    balance, utc(clock.instant()), id);
            contribution.incrementWriteCount(1);
            String currency = (String) account.get("currency");
            log.info("end of day {}: clearing account {} received {} that day; balance posted: {}", businessDate,
                    account.get("account_number"), EndOfDayJobConfig.money(movedThatDay, currency),
                    EndOfDayJobConfig.money(balance, currency));
        }
        return RepeatStatus.FINISHED;
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
