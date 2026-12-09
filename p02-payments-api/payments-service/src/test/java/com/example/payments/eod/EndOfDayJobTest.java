package com.example.payments.eod;

import com.example.ledger.model.Money;
import com.example.payments.corebanking.AccountStatus;
import com.example.payments.corebanking.CoreBankingClient;
import com.example.payments.corebanking.CoreBankingUnavailableException;
import com.example.payments.domain.AccountEntity;
import com.example.payments.domain.AccountKind;
import com.example.payments.domain.AccountRepository;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.processing.Booking;
import com.example.payments.processing.PaymentService;
import com.example.payments.support.MutableClock;
import com.example.payments.support.TestData;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobInstanceAlreadyCompleteException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import static com.example.payments.support.TestData.instruction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

/**
 * The end-of-day job on H2, against payments made by the real service. Each test closes its own business
 * dates: Spring Batch remembers every date it closed, and the H2 database lives as long as the test JVM.
 */
@SpringBootTest
@ActiveProfiles("h2")
class EndOfDayJobTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClock {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.parse("2026-12-09T09:00:00Z"), ZoneId.of("Europe/Paris"));
        }
    }

    @Autowired
    PaymentService service;
    @Autowired
    JobLauncher launcher;
    @Autowired
    Job endOfDayJob;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    AccountRepository accounts;

    @MockitoBean
    CoreBankingClient coreBanking;
    @MockitoSpyBean
    Booking booking;

    @Test
    void theEndOfDayMarksPaymentsStillWaitingAndPostsTheClearingBalance() throws Exception {
        LocalDate day = openDay("2026-12-09");
        UUID booked = pay("125.50", AccountStatus.OPEN, null);
        UUID rejected = pay("5.00", AccountStatus.BLOCKED, null);
        UUID later = pay("20.00", AccountStatus.OPEN, day.plusDays(7)); // VALIDATED, waits for 16 December
        UUID received = payWhileCoreBankingIsDown("30.00");
        UUID validated = payWhileTheAccountsStayBusy("40.00");
        assertThat(statusOf(received)).isEqualTo(PaymentStatus.RECEIVED);
        assertThat(statusOf(validated)).isEqualTo(PaymentStatus.VALIDATED);

        JobExecution run = close(day);

        assertThat(run.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(run.getExitStatus().getExitCode()).isEqualTo(EndOfDayJobConfig.UNPROCESSED);
        assertThat(run.getExitStatus().getExitDescription()).isEqualTo(
                "2 payment(s) due by 2026-12-09 still not booked or rejected");
        assertThat(EndOfDayRunner.exitCodeOf(run)).isEqualTo(EndOfDayRunner.CLOSED_WITH_UNPROCESSED);
        assertThat(markOf(received)).isEqualTo(day);
        assertThat(markOf(validated)).isEqualTo(day);
        assertThat(markOf(booked)).isNull();
        assertThat(markOf(rejected)).isNull();
        assertThat(markOf(later)).isNull(); // not due yet: not unprocessed
        StepExecution marking = step(run, "markUnprocessed");
        assertThat(marking.getReadCount()).isEqualTo(2);
        assertThat(marking.getWriteCount()).isEqualTo(2);
        // The clearing account received 125.50 from the booked payment; its balance row is set only now.
        assertThat(balance("CLEARINGEUR")).isEqualByComparingTo("125.50");
        assertThat(balance(TestData.DEBTOR_IBAN)).isEqualByComparingTo("874.50");
    }

    @Test
    void aClosedDateIsNotRunTwiceAndALaterDayKeepsTheFirstMark() throws Exception {
        LocalDate day = openDay("2026-12-14");
        UUID received = payWhileCoreBankingIsDown("30.00");
        assertThat(close(day).getExitStatus().getExitCode()).isEqualTo(EndOfDayJobConfig.UNPROCESSED);

        assertThatThrownBy(() -> close(day)).isInstanceOf(JobInstanceAlreadyCompleteException.class);

        JobExecution nextDay = close(day.plusDays(1));
        assertThat(nextDay.getExitStatus().getExitCode()).isEqualTo(EndOfDayJobConfig.UNPROCESSED);
        assertThat(markOf(received)).isEqualTo(day); // first unprocessed on the 14th, still so on the 15th
    }

    @Test
    void aFailedRunIsRestartedAtTheStepThatFailed() throws Exception {
        LocalDate day = openDay("2026-12-21");
        pay("10.00", AccountStatus.OPEN, null);
        UUID received = payWhileCoreBankingIsDown("30.00");
        // A wrong manual entry: the clearing account would go to -490.00, which the database refuses.
        Long clearing = jdbc.queryForObject("SELECT id FROM account WHERE account_number = 'CLEARINGEUR'", Long.class);
        jdbc.update("""
                INSERT INTO ledger_entry (entry_ref, account_id, amount, currency, reference, posted_at)
                VALUES ('manual-1', ?, -500.000, 'EUR', 'manual adjustment', ?)""",
                clearing, OffsetDateTime.of(2026, 12, 21, 9, 30, 0, 0, ZoneOffset.UTC));

        JobExecution failed = close(day);

        assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(EndOfDayRunner.exitCodeOf(failed)).isEqualTo(EndOfDayRunner.FAILED);
        assertThat(step(failed, "markUnprocessed").getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(step(failed, "postClearingBalances").getStatus()).isEqualTo(BatchStatus.FAILED);
        assertThat(markOf(received)).isEqualTo(day);

        jdbc.update("DELETE FROM ledger_entry WHERE entry_ref = 'manual-1'"); // operations fix the data

        JobExecution restart = close(day);

        assertThat(restart.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        // Only the step that failed ran again; the exit status still reports the unprocessed payment.
        assertThat(restart.getStepExecutions()).extracting(StepExecution::getStepName)
                .containsExactly("postClearingBalances");
        assertThat(restart.getExitStatus().getExitCode()).isEqualTo(EndOfDayJobConfig.UNPROCESSED);
        assertThat(balance("CLEARINGEUR")).isEqualByComparingTo("10.00");
    }

    @Test
    void aDayWithNothingWaitingClosesCleanly() throws Exception {
        LocalDate day = openDay("2026-12-28");
        pay("10.00", AccountStatus.OPEN, null);

        JobExecution run = close(day);

        assertThat(run.getExitStatus()).isEqualTo(ExitStatus.COMPLETED);
        assertThat(EndOfDayRunner.exitCodeOf(run)).isEqualTo(EndOfDayRunner.CLOSED);
    }

    /** Empty tables, Alice with 1000.00 EUR, an empty clearing account, and the clock at 10:00 that day. */
    private LocalDate openDay(String date) {
        LocalDate day = LocalDate.parse(date);
        clock.set(day.atTime(10, 0).atZone(ZoneId.of("Europe/Paris")).toInstant());
        jdbc.update("DELETE FROM outbox_event");
        jdbc.update("DELETE FROM ledger_entry");
        jdbc.update("DELETE FROM idempotency_record");
        jdbc.update("DELETE FROM payment");
        jdbc.update("DELETE FROM account");
        accounts.save(AccountEntity.open(TestData.DEBTOR_IBAN, "Alice Martin", AccountKind.CUSTOMER,
                Money.of("1000.00", "EUR"), clock.instant()));
        accounts.save(AccountEntity.open("CLEARINGEUR", "Clearing EUR", AccountKind.CLEARING,
                Money.of("0.00", "EUR"), clock.instant()));
        return day;
    }

    private JobExecution close(LocalDate day) throws Exception {
        return launcher.run(endOfDayJob, new JobParametersBuilder()
                .addLocalDate(EndOfDayJobConfig.BUSINESS_DATE, day).toJobParameters());
    }

    private UUID pay(String amount, AccountStatus debtorAccount, LocalDate requestedDate) {
        // doReturn/doThrow, not when(...): when() would call the mock, which may be set to throw by now.
        doReturn(debtorAccount).when(coreBanking).accountStatus(any());
        PaymentInstruction base = instruction(amount);
        PaymentInstruction payment = new PaymentInstruction(base.debtor(), base.creditor(), base.amount(),
                base.remittanceInformation(), requestedDate);
        return service.submit("payments-client", UUID.randomUUID().toString(), payment).paymentId();
    }

    private UUID payWhileCoreBankingIsDown(String amount) {
        doThrow(new CoreBankingUnavailableException("no answer")).when(coreBanking).accountStatus(any());
        return service.submit("payments-client", UUID.randomUUID().toString(), instruction(amount)).paymentId();
    }

    /** Every booking attempt loses an optimistic-locking race: the payment is left VALIDATED. */
    private UUID payWhileTheAccountsStayBusy(String amount) {
        doReturn(AccountStatus.OPEN).when(coreBanking).accountStatus(any());
        doThrow(new ObjectOptimisticLockingFailureException(AccountEntity.class, 1L)).when(booking).book(any(), any());
        return service.submit("payments-client", UUID.randomUUID().toString(), instruction(amount)).paymentId();
    }

    private PaymentStatus statusOf(UUID payment) {
        return PaymentStatus.valueOf(
                jdbc.queryForObject("SELECT status FROM payment WHERE id = ?", String.class, payment));
    }

    private LocalDate markOf(UUID payment) {
        return jdbc.queryForObject("SELECT eod_unprocessed_on FROM payment WHERE id = ?", LocalDate.class, payment);
    }

    private BigDecimal balance(String accountNumber) {
        return jdbc.queryForObject("SELECT balance FROM account WHERE account_number = ?", BigDecimal.class,
                accountNumber);
    }

    private static StepExecution step(JobExecution run, String name) {
        return run.getStepExecutions().stream().filter(s -> s.getStepName().equals(name)).findFirst().orElseThrow();
    }
}
