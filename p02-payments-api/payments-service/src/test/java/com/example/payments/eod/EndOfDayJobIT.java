package com.example.payments.eod;

import com.example.payments.config.DemoData;
import com.example.payments.support.AbstractIntegrationIT;
import com.example.payments.support.TestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The end-of-day job on PostgreSQL: its Flyway-created BATCH_* tables, PostgreSQL paging by payment id
 * over several pages, and the clearing step. Its payments are dated March 2020, a date no other test
 * uses, so the job sees only them; they are removed afterwards (the database is shared by every IT).
 */
class EndOfDayJobIT extends AbstractIntegrationIT {

    static final LocalDate DAY = LocalDate.of(2020, 3, 2);
    static final String CLIENT = "eod-it";

    @Autowired
    JobLauncher launcher;
    @Autowired
    Job endOfDayJob;
    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void removeThisTestsRows() {
        jdbc.update("DELETE FROM payment WHERE client_id = ?", CLIENT);
        jdbc.update("DELETE FROM ledger_entry WHERE reference = ?", CLIENT);
        jdbc.update("DELETE FROM account WHERE account_number = 'CLEARINGSEK'");
    }

    @Test
    void theJobMarksEveryWaitingPaymentPageByPageAndPostsTheClearingBalance() throws Exception {
        insertPayments(250, "RECEIVED", DAY);             // waiting: must be marked
        insertPayments(5, "BOOKED", DAY);                 // done
        insertPayments(5, "REJECTED", DAY);               // done
        insertPayments(5, "VALIDATED", DAY.plusDays(1));  // not due yet
        // A clearing account of its own (SEK: no payment of the service uses it) with one entry that day.
        OffsetDateTime opened = OffsetDateTime.of(2020, 3, 2, 8, 0, 0, 0, ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO account (account_number, owner_name, currency, balance, kind, version, created_at, updated_at)
                VALUES ('CLEARINGSEK', 'Clearing SEK (end-of-day test)', 'SEK', 0, 'CLEARING', 0, ?, ?)""",
                opened, opened);
        Long clearing = jdbc.queryForObject("SELECT id FROM account WHERE account_number = 'CLEARINGSEK'", Long.class);
        jdbc.update("""
                INSERT INTO ledger_entry (entry_ref, account_id, amount, currency, reference, posted_at)
                VALUES ('eod-it-1', ?, 42.000, 'SEK', ?, ?)""",
                clearing, CLIENT, OffsetDateTime.of(2020, 3, 2, 10, 0, 0, 0, ZoneOffset.UTC));

        long start = System.nanoTime();
        JobExecution run = launcher.run(endOfDayJob, new JobParametersBuilder()
                .addLocalDate(EndOfDayJobConfig.BUSINESS_DATE, DAY).toJobParameters());
        long tookMillis = Duration.ofNanos(System.nanoTime() - start).toMillis();

        assertThat(run.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(run.getExitStatus().getExitCode()).isEqualTo(EndOfDayJobConfig.UNPROCESSED);
        assertThat(run.getExitStatus().getExitDescription())
                .isEqualTo("250 payment(s) due by 2020-03-02 still not booked or rejected");
        StepExecution marking = run.getStepExecutions().stream()
                .filter(s -> s.getStepName().equals("markUnprocessed")).findFirst().orElseThrow();
        assertThat(marking.getReadCount()).isEqualTo(250);
        assertThat(marking.getWriteCount()).isEqualTo(250);
        assertThat(marked(DAY)).isEqualTo(250);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment WHERE client_id = ? AND eod_unprocessed_on IS NULL",
                Long.class, CLIENT)).isEqualTo(15);
        assertThat(jdbc.queryForObject("SELECT balance FROM account WHERE account_number = 'CLEARINGSEK'",
                BigDecimal.class)).isEqualByComparingTo("42.00");

        // The next day, the same 250 are still waiting and the 5 VALIDATED ones are now due as well.
        JobExecution nextDay = launcher.run(endOfDayJob, new JobParametersBuilder()
                .addLocalDate(EndOfDayJobConfig.BUSINESS_DATE, DAY.plusDays(1)).toJobParameters());
        assertThat(nextDay.getExitStatus().getExitDescription())
                .isEqualTo("255 payment(s) due by 2020-03-03 still not booked or rejected");
        assertThat(marked(DAY)).isEqualTo(250);            // the first date is kept
        assertThat(marked(DAY.plusDays(1))).isEqualTo(5);

        System.out.printf("RESULT end of day on PostgreSQL: %d waiting payments marked in %d chunk commits "
                        + "(chunk size %d), exit status %s, %d ms%n", marking.getWriteCount(), marking.getCommitCount(),
                EndOfDayJobConfig.CHUNK, run.getExitStatus().getExitCode(), tookMillis);
    }

    private long marked(LocalDate day) {
        return jdbc.queryForObject("SELECT count(*) FROM payment WHERE client_id = ? AND eod_unprocessed_on = ?",
                Long.class, CLIENT, day);
    }

    /** Payments written straight into the table, in the given state, with synthetic accounts. */
    private void insertPayments(int count, String status, LocalDate executionDate) {
        Timestamp created = Timestamp.from(Instant.parse("2020-03-02T08:00:00Z"));
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new Object[]{UUID.randomUUID(), CLIENT, status, "Demo Customer", DemoData.frenchIban(33),
                    TestData.DEBTOR_BIC, "Bob Schmidt", TestData.CREDITOR_IBAN, TestData.CREDITOR_BIC,
                    new BigDecimal("1.00"), "EUR", "end-of-day test", executionDate, executionDate, created, created});
        }
        jdbc.batchUpdate("""
                INSERT INTO payment (id, client_id, status, debtor_name, debtor_iban, debtor_bic, creditor_name,
                    creditor_iban, creditor_bic, amount, currency, remittance_information, requested_execution_date,
                    execution_date, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)""", rows);
    }
}
