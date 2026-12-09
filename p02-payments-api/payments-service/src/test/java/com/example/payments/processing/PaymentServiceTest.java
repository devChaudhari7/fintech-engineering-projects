package com.example.payments.processing;

import com.example.ledger.model.Money;
import com.example.payments.api.ApiProblemException;
import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.api.Problem;
import com.example.payments.corebanking.AccountStatus;
import com.example.payments.corebanking.CoreBankingClient;
import com.example.payments.corebanking.CoreBankingUnavailableException;
import com.example.payments.domain.AccountEntity;
import com.example.payments.domain.AccountKind;
import com.example.payments.domain.AccountRepository;
import com.example.payments.domain.LedgerEntryEntity;
import com.example.payments.domain.LedgerEntryRepository;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentInstruction.Party;
import com.example.payments.domain.PaymentRepository;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.idempotency.IdempotencyRecord;
import com.example.payments.idempotency.IdempotencyStore;
import com.example.payments.idempotency.RequestFingerprint;
import com.example.payments.support.MutableClock;
import com.example.payments.support.TestData;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.slf4j.MDC;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * The payment flow on H2, with a clock the test moves: booking, rejection, cut-off, and every idempotency
 * answer (replay, 409 key reused, 409 in progress, resuming a request that died). The real races need
 * PostgreSQL and real threads: see PaymentApiIT and OptimisticLockingIT.
 */
@SpringBootTest
@ActiveProfiles("h2")
class PaymentServiceTest {

    /** Wednesday 9 December 2026, 10:00 in Paris: a business day, before the 16:00 cut-off. */
    static final Instant MORNING = Instant.parse("2026-12-09T09:00:00Z");
    static final String CLIENT = "payments-client";

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClock {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(MORNING, ZoneId.of("Europe/Paris"));
        }
    }

    @Autowired
    PaymentService service;
    @Autowired
    MutableClock clock;
    @Autowired
    AccountRepository accounts;
    @Autowired
    LedgerEntryRepository entries;
    @Autowired
    PaymentRepository payments;
    @Autowired
    IdempotencyStore idempotency;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry meters;
    @Autowired
    ObjectMapper json;

    @Autowired
    CatchUpJob catchUp;

    /** The real Booking, which a test can make fail on purpose. */
    @MockitoSpyBean
    Booking booking;

    /** Core banking is a separate system: here it answers whatever the test says. */
    @MockitoBean
    CoreBankingClient coreBanking;

    @BeforeEach
    void freshLedger() {
        clock.set(MORNING);
        when(coreBanking.accountStatus(any())).thenReturn(AccountStatus.OPEN);
        // H2 is shared by every test context in this JVM: start each test from a known state.
        jdbc.update("DELETE FROM ledger_entry");
        jdbc.update("DELETE FROM idempotency_record");
        jdbc.update("DELETE FROM payment");
        jdbc.update("DELETE FROM account");
        accounts.save(AccountEntity.open(TestData.DEBTOR_IBAN, "Alice Martin", AccountKind.CUSTOMER,
                Money.of("1000.00", "EUR"), MORNING));
        accounts.save(AccountEntity.open("CLEARINGEUR", "Clearing EUR", AccountKind.CLEARING,
                Money.of("0.00", "EUR"), MORNING));
    }

    @Test
    void aNewPaymentIsBookedAndAnsweredWith201() throws Exception {
        SubmissionResult result = service.submit(CLIENT, "key-booked-1", instruction("125.50"));

        assertThat(result.status()).isEqualTo(201);
        assertThat(result.replayed()).isFalse();
        JsonNode body = json.readTree(result.body());
        assertThat(body.path("status").asText()).isEqualTo("BOOKED");
        assertThat(body.path("paymentId").asText()).isEqualTo(result.paymentId().toString());
        assertThat(aliceBalance()).isEqualTo(Money.of("874.50", "EUR"));
        assertThat(entries.findByReferenceOrderByEntryRefAsc(result.paymentId().toString()))
                .extracting(LedgerEntryEntity::getAmount).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("-125.50"), new BigDecimal("125.50"));
        assertThat(idempotency.find(CLIENT, "key-booked-1")).get()
                .returns(true, IdempotencyRecord::completed)
                .returns(result.body(), IdempotencyRecord::responseBody);
    }

    @Test
    void theSameKeyAndTheSamePaymentReplayTheFirstAnswer() {
        SubmissionResult first = service.submit(CLIENT, "key-replay-1", instruction("125.50"));
        // Same meaning, other spelling: the fingerprint is of the payment, not of the bytes.
        SubmissionResult again = service.submit(CLIENT, "key-replay-1", instruction("125.5"));

        assertThat(again.replayed()).isTrue();
        assertThat(again.status()).isEqualTo(first.status());
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(payments.count()).isEqualTo(1);
        assertThat(aliceBalance()).isEqualTo(Money.of("874.50", "EUR"));
    }

    @Test
    void theSameKeyForAnotherPaymentIs409() {
        service.submit(CLIENT, "key-reused-1", instruction("125.50"));

        assertThatThrownBy(() -> service.submit(CLIENT, "key-reused-1", instruction("99.00")))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        e -> assertThat(e.problem()).isEqualTo(Problem.IDEMPOTENCY_KEY_REUSED));
        assertThat(payments.count()).isEqualTo(1);
    }

    @Test
    void keysBelongToOneClient() {
        service.submit(CLIENT, "key-shared-1", instruction("10.00"));

        SubmissionResult other = service.submit("another-client", "key-shared-1", instruction("10.00"));

        assertThat(other.replayed()).isFalse();
        assertThat(payments.count()).isEqualTo(2);
    }

    @Test
    void insufficientFundsIs422AndItsReplayIs422Too() throws Exception {
        SubmissionResult result = service.submit(CLIENT, "key-funds-1", instruction("1000.01"));

        assertThat(result.status()).isEqualTo(422);
        JsonNode problem = json.readTree(result.body());
        assertThat(problem.path("code").asText()).isEqualTo("PAY-422-REJECTED");
        assertThat(problem.path("statusReason").asText()).isEqualTo("AM04: insufficient funds");
        assertThat(problem.path("paymentId").asText()).isEqualTo(result.paymentId().toString());
        assertThat(problem.path("instance").asText()).isEqualTo("/payments/" + result.paymentId());
        assertThat(payments.findById(result.paymentId())).get()
                .returns(PaymentStatus.REJECTED, Payment::getStatus);
        assertThat(aliceBalance()).isEqualTo(Money.of("1000.00", "EUR"));
        assertThat(entries.count()).isZero();

        SubmissionResult again = service.submit(CLIENT, "key-funds-1", instruction("1000.01"));
        assertThat(again.status()).isEqualTo(422);
        assertThat(again.replayed()).isTrue();
    }

    @Test
    void afterTheCutOffThePaymentWaitsForTheNextBusinessDay() throws Exception {
        clock.set(Instant.parse("2026-12-09T15:30:00Z")); // 16:30 in Paris

        SubmissionResult result = service.submit(CLIENT, "key-late-1", instruction("125.50"));

        assertThat(result.status()).isEqualTo(202);
        JsonNode body = json.readTree(result.body());
        assertThat(body.path("status").asText()).isEqualTo("VALIDATED");
        assertThat(body.path("executionDate").asText()).isEqualTo("2026-12-10");
        assertThat(entries.count()).isZero();
        assertThat(aliceBalance()).isEqualTo(Money.of("1000.00", "EUR"));
    }

    @Test
    void aKeyStillInProgressIs409WithRetryAfter() {
        PaymentInstruction payment = instruction("125.50");
        UUID running = UUID.randomUUID();
        // Another request claimed the key a moment ago and is still working.
        idempotency.claim(CLIENT, "key-busy-1", RequestFingerprint.of(payment), running, MORNING);

        assertThatThrownBy(() -> service.submit(CLIENT, "key-busy-1", payment))
                .isInstanceOfSatisfying(ApiProblemException.class, e -> {
                    assertThat(e.problem()).isEqualTo(Problem.REQUEST_IN_PROGRESS);
                    assertThat(e.headers().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
                    assertThat(e.toProblemDetail().getProperties()).containsEntry("paymentId", running);
                });
    }

    @Test
    void aRequestThatDiedHalfwayIsResumedByARetryAfterTheLease() {
        // T1 committed (key claimed, payment RECEIVED), then the process died before T2.
        PaymentInstruction payment = instruction("125.50");
        UUID orphan = UUID.randomUUID();
        LocalDate today = LocalDate.of(2026, 12, 9);
        idempotency.claim(CLIENT, "key-orphan-1", RequestFingerprint.of(payment), orphan, MORNING);
        payments.save(Payment.received(orphan, CLIENT, payment, today, today, "corr-orphan", MORNING));

        clock.advance(Duration.ofSeconds(10));
        assertThatThrownBy(() -> service.submit(CLIENT, "key-orphan-1", payment))
                .as("within the 30 s lease the first request may still be running")
                .isInstanceOf(ApiProblemException.class);

        clock.advance(Duration.ofSeconds(21));
        SubmissionResult result = service.submit(CLIENT, "key-orphan-1", payment);

        assertThat(result.status()).isEqualTo(201);
        assertThat(result.paymentId()).isEqualTo(orphan);
        assertThat(payments.count()).isEqualTo(1);
        assertThat(aliceBalance()).isEqualTo(Money.of("874.50", "EUR"));
    }

    @Test
    void aBookingThatLosesAVersionRaceIsRetriedAndBookedOnce() {
        double before = meters.counter("payments.booking.conflicts").count();
        doThrow(new ObjectOptimisticLockingFailureException(AccountEntity.class, 1L))
                .doCallRealMethod()
                .when(booking).book(any(), any());

        SubmissionResult result = service.submit(CLIENT, "key-retry-1", instruction("125.50"));

        assertThat(result.status()).isEqualTo(201);
        assertThat(meters.counter("payments.booking.conflicts").count() - before).isEqualTo(1.0);
        assertThat(aliceBalance()).isEqualTo(Money.of("874.50", "EUR"));
    }

    @Test
    void whenTheAccountsStayBusyThePaymentWaitsValidatedInsteadOfFailing() throws Exception {
        double before = meters.counter("payments.booking.gave.up").count();
        doThrow(new ObjectOptimisticLockingFailureException(AccountEntity.class, 1L))
                .when(booking).book(any(), any());

        SubmissionResult result = service.submit(CLIENT, "key-busy-ledger-1", instruction("125.50"));

        assertThat(result.status()).isEqualTo(202);
        assertThat(json.readTree(result.body()).path("status").asText()).isEqualTo("VALIDATED");
        assertThat(meters.counter("payments.booking.gave.up").count() - before).isEqualTo(1.0);
        assertThat(entries.count()).isZero();
    }

    @ParameterizedTest(name = "core banking says {0}: 422 {1}")
    @CsvSource({
            "BLOCKED, AC06: debtor account is blocked",
            "CLOSED,  AC04: debtor account is closed",
            "UNKNOWN, AC01: debtor account is not held at this bank"})
    void anAccountCoreBankingRefusesIsRejected(AccountStatus status, String reason) throws Exception {
        when(coreBanking.accountStatus(TestData.DEBTOR_IBAN)).thenReturn(status);

        SubmissionResult result = service.submit(CLIENT, "key-core-" + status, instruction("125.50"));

        assertThat(result.status()).isEqualTo(422);
        assertThat(json.readTree(result.body()).path("statusReason").asText()).isEqualTo(reason);
        assertThat(entries.count()).isZero();
    }

    @Test
    void whenCoreBankingDoesNotAnswerThePaymentWaitsAndTheCatchUpJobFinishesIt() throws Exception {
        when(coreBanking.accountStatus(any())).thenThrow(new CoreBankingUnavailableException("circuit breaker is open"));

        SubmissionResult result = service.submit(CLIENT, "key-core-down-1", instruction("125.50"));

        assertThat(result.status()).isEqualTo(202);
        assertThat(json.readTree(result.body()).path("status").asText()).isEqualTo("RECEIVED");
        assertThat(entries.count()).isZero();

        // Core banking is back. Within the 30 s lease the job leaves the payment alone; after it, it books it.
        // (doReturn, not when(...): when() would call the stub that still throws.)
        doReturn(AccountStatus.OPEN).when(coreBanking).accountStatus(any());
        clock.advance(Duration.ofSeconds(10));
        assertThat(catchUp.run()).isZero();
        clock.advance(Duration.ofSeconds(21));
        assertThat(catchUp.run()).isEqualTo(1);

        assertThat(payments.findById(result.paymentId())).get().returns(PaymentStatus.BOOKED, Payment::getStatus);
        assertThat(aliceBalance()).isEqualTo(Money.of("874.50", "EUR"));
        assertThat(catchUp.run()).as("nothing left to do").isZero();
    }

    @Test
    void theCatchUpJobWorksUnderThePaymentsOriginalCorrelationId() {
        when(coreBanking.accountStatus(any())).thenThrow(new CoreBankingUnavailableException("timeout"));
        MDC.put(CorrelationIdFilter.MDC_KEY, "corr-from-the-request");
        try {
            service.submit(CLIENT, "key-corr-1", instruction("10.00"));
        } finally {
            MDC.remove(CorrelationIdFilter.MDC_KEY);
        }
        List<String> seen = new ArrayList<>();
        doAnswer(call -> {
            seen.add(MDC.get(CorrelationIdFilter.MDC_KEY));
            return AccountStatus.OPEN;
        }).when(coreBanking).accountStatus(any());
        clock.advance(Duration.ofSeconds(31));

        assertThat(catchUp.run()).isEqualTo(1);
        assertThat(seen).as("core banking is asked under the request's id").containsExactly("corr-from-the-request");
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).as("the job's thread is left clean").isNull();
    }

    @Test
    void oneFailingPaymentDoesNotStopTheCatchUpJob() {
        when(coreBanking.accountStatus(any())).thenThrow(new CoreBankingUnavailableException("timeout"));
        SubmissionResult older = service.submit(CLIENT, "key-batch-1", instruction("10.00"));
        clock.advance(Duration.ofSeconds(1));
        SubmissionResult newer = service.submit(CLIENT, "key-batch-2", instruction("20.00"));
        doReturn(AccountStatus.OPEN).when(coreBanking).accountStatus(any());
        // The older payment hits a bug while booking; the job must log it and still book the newer one.
        doThrow(new IllegalStateException("a bug")).doCallRealMethod().when(booking).book(any(), any());
        clock.advance(Duration.ofSeconds(31));

        assertThat(catchUp.run()).isEqualTo(2);

        assertThat(payments.findById(older.paymentId())).get().returns(PaymentStatus.RECEIVED, Payment::getStatus);
        assertThat(payments.findById(newer.paymentId())).get().returns(PaymentStatus.BOOKED, Payment::getStatus);
    }

    @Test
    void aPaymentReceivedAfterTheCutOffIsBookedByTheCatchUpJobOnItsExecutionDate() throws Exception {
        clock.set(Instant.parse("2026-12-09T15:30:00Z")); // 16:30 in Paris
        SubmissionResult result = service.submit(CLIENT, "key-tomorrow-1", instruction("125.50"));
        assertThat(result.status()).isEqualTo(202);

        clock.set(Instant.parse("2026-12-09T22:00:00Z")); // 23:00, still the 9th in Paris
        assertThat(catchUp.run()).isZero();
        clock.set(Instant.parse("2026-12-10T08:00:00Z")); // 09:00 on the 10th, its execution date
        assertThat(catchUp.run()).isEqualTo(1);

        assertThat(payments.findById(result.paymentId())).get().returns(PaymentStatus.BOOKED, Payment::getStatus);
    }

    private Money aliceBalance() {
        return accounts.findByAccountNumber(TestData.DEBTOR_IBAN).orElseThrow().balance();
    }

    private static PaymentInstruction instruction(String amount) {
        return new PaymentInstruction(
                new Party("Alice Martin", Iban.parse(TestData.DEBTOR_IBAN), new Bic(TestData.DEBTOR_BIC)),
                new Party("Bob Schmidt", Iban.parse(TestData.CREDITOR_IBAN), new Bic(TestData.CREDITOR_BIC)),
                Money.of(amount, "EUR"), "Invoice 2026-0042", null);
    }
}
