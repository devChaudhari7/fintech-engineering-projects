package com.example.payments.eod;

import com.example.payments.config.PaymentsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobExecutionListener;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.ItemWriter;
import org.springframework.batch.item.database.JdbcPagingItemReader;
import org.springframework.batch.item.database.Order;
import org.springframework.batch.item.database.builder.JdbcPagingItemReaderBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Map;
import java.util.UUID;

/**
 * The end-of-day job, run once per business day after the cut-off (EndOfDayRunner, profile "eod"):
 *
 * <pre>
 *   1. markUnprocessed       payments due by that date that are still RECEIVED or VALIDATED get
 *                            eod_unprocessed_on = the date: the list operations must investigate
 *   2. postClearingBalances  the clearing accounts' balances, never updated per payment (hot account),
 *                            are set from their ledger entries
 * </pre>
 *
 * Spring Batch records every run in its BATCH_* tables. A run that failed can be started again for the
 * same date and resumes at the step that failed; a date that completed cannot be run twice by accident.
 */
@Configuration(proxyBeanMethods = false)
public class EndOfDayJobConfig {

    private static final Logger log = LoggerFactory.getLogger(EndOfDayJobConfig.class);

    public static final String JOB_NAME = "endOfDay";
    public static final String BUSINESS_DATE = "businessDate";
    /** "Unprocessed" at the end of a business date: the reader and the exit status use this same rule. */
    static final String STILL_WAITING = "status IN ('RECEIVED', 'VALIDATED') AND execution_date <= :businessDate";
    /** Exit status of a run that completed but found unprocessed payments: a person must look at them. */
    public static final String UNPROCESSED = "COMPLETED_WITH_UNPROCESSED";
    /** Rows per transaction: a failure rolls back at most 100 marks, and a restart resumes after the last commit. */
    static final int CHUNK = 100;

    @Bean
    Job endOfDayJob(JobRepository jobs, Step markUnprocessed, Step postClearingBalances,
                    NamedParameterJdbcTemplate sql) {
        return new JobBuilder(JOB_NAME, jobs)
                .start(markUnprocessed)
                .next(postClearingBalances)
                .listener(new UnprocessedPaymentsExitStatus(sql))
                .build();
    }

    @Bean
    Step markUnprocessed(JobRepository jobs, PlatformTransactionManager transactions,
                         JdbcPagingItemReader<UnprocessedPayment> unprocessedPayments,
                         ItemWriter<UnprocessedPayment> unprocessedPaymentMarker) {
        return new StepBuilder("markUnprocessed", jobs)
                .<UnprocessedPayment, UnprocessedPayment>chunk(CHUNK, transactions)
                .reader(unprocessedPayments)
                .writer(unprocessedPaymentMarker)
                .build();
    }

    @Bean
    Step postClearingBalances(JobRepository jobs, PlatformTransactionManager transactions, JdbcTemplate jdbc,
                              PaymentsProperties payments, Clock clock) {
        return new StepBuilder("postClearingBalances", jobs)
                .tasklet(new PostClearingBalances(jdbc, payments.execution().zone(), clock), transactions)
                .build();
    }

    /**
     * Reads page by page, ordered by id, each page starting after the last id of the previous one
     * ("keyset paging"). Rows that leave the result while the job runs therefore never make it skip others,
     * as OFFSET paging would. {@code @StepScope}: created per run, with that run's business date.
     */
    @Bean
    @StepScope
    JdbcPagingItemReader<UnprocessedPayment> unprocessedPayments(
            DataSource dataSource, @Value("#{jobParameters['" + BUSINESS_DATE + "']}") LocalDate businessDate) {
        return new JdbcPagingItemReaderBuilder<UnprocessedPayment>()
                .name("unprocessedPayments")
                .dataSource(dataSource)
                .selectClause("SELECT id, status, execution_date, amount, currency")
                .fromClause("FROM payment")
                .whereClause("WHERE " + STILL_WAITING)
                .parameterValues(Map.of("businessDate", businessDate))
                .sortKeys(Map.of("id", Order.ASCENDING))
                .rowMapper((rs, n) -> new UnprocessedPayment(rs.getObject("id", UUID.class), rs.getString("status"),
                        rs.getObject("execution_date", LocalDate.class), rs.getBigDecimal("amount"),
                        rs.getString("currency")))
                .pageSize(CHUNK)
                .build();
    }

    /** Marks each payment with the first date it was found unprocessed (a later run keeps that date). */
    @Bean
    @StepScope
    ItemWriter<UnprocessedPayment> unprocessedPaymentMarker(
            JdbcTemplate jdbc, @Value("#{jobParameters['" + BUSINESS_DATE + "']}") LocalDate businessDate) {
        return chunk -> {
            for (UnprocessedPayment payment : chunk) {
                log.info("end of day {}: payment {} is still {} (execution date {}, {})", businessDate, payment.id(),
                        payment.status(), payment.executionDate(), money(payment.amount(), payment.currency()));
            }
            jdbc.batchUpdate("UPDATE payment SET eod_unprocessed_on = ? WHERE id = ? AND eod_unprocessed_on IS NULL",
                    chunk.getItems(), CHUNK, (statement, payment) -> {
                        statement.setObject(1, businessDate);
                        statement.setObject(2, payment.id());
                    });
        };
    }

    /** "30.00 EUR": the column keeps 3 decimals for every currency; logs show the currency's own. */
    static String money(BigDecimal amount, String currency) {
        int digits = Currency.getInstance(currency).getDefaultFractionDigits();
        return amount.setScale(digits, RoundingMode.HALF_EVEN).toPlainString() + " " + currency;
    }

    public record UnprocessedPayment(UUID id, String status, LocalDate executionDate, BigDecimal amount,
                                     String currency) {
    }

    /**
     * Turns "completed, but N payments are unprocessed" into its own exit status, for EndOfDayRunner.
     *
     * <p>It counts in the database rather than reading step 1's read count: a restarted run skips the
     * steps that had already completed, so its step 1 count would be missing.
     */
    static class UnprocessedPaymentsExitStatus implements JobExecutionListener {

        private final NamedParameterJdbcTemplate sql;

        UnprocessedPaymentsExitStatus(NamedParameterJdbcTemplate sql) {
            this.sql = sql;
        }

        @Override
        public void afterJob(JobExecution execution) {
            if (execution.getStatus() != BatchStatus.COMPLETED) {
                return;
            }
            LocalDate businessDate = execution.getJobParameters().getLocalDate(BUSINESS_DATE);
            Long unprocessed = sql.queryForObject("SELECT count(*) FROM payment WHERE " + STILL_WAITING,
                    Map.of("businessDate", businessDate), Long.class);
            if (unprocessed != null && unprocessed > 0) {
                execution.setExitStatus(new ExitStatus(UNPROCESSED, unprocessed + " payment(s) due by "
                        + businessDate + " still not booked or rejected"));
            }
        }
    }
}
