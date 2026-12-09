package com.example.payments.processing;

import com.example.ledger.model.Money;
import com.example.payments.config.DemoData;
import com.example.payments.domain.AccountEntity;
import com.example.payments.domain.AccountRepository;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentInstruction.Party;
import com.example.payments.support.AbstractIntegrationIT;
import com.example.payments.support.TestData;
import com.example.payments.support.TestIssuer;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Optimistic locking on PostgreSQL, twice: once step by step (two transactions, one stale), once under
 * load (16 threads paying from one account) with the books checked to the cent afterwards.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("demo")
class OptimisticLockingIT extends AbstractIntegrationIT {

    @Autowired
    AccountRepository accounts;
    @Autowired
    PlatformTransactionManager transactions;
    @Autowired
    PaymentService service;
    @Autowired
    MeterRegistry meters;

    @Test
    void anUpdateBasedOnAStaleReadFailsInsteadOfOverwriting() {
        String number = DemoData.frenchIban(20);
        AccountEntity start = accounts.findByAccountNumber(number).orElseThrow();
        TransactionTemplate first = new TransactionTemplate(transactions);
        TransactionTemplate second = new TransactionTemplate(transactions);
        second.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThatThrownBy(() -> first.executeWithoutResult(status -> {
            AccountEntity stale = accounts.findByAccountNumber(number).orElseThrow(); // reads version N
            // Meanwhile a second transaction debits 10.00 and commits: the row is now at version N + 1.
            second.executeWithoutResult(inner -> {
                AccountEntity fresh = accounts.findByAccountNumber(number).orElseThrow();
                fresh.setBalance(fresh.balance().minus(Money.of("10.00", "EUR")), Instant.now());
            });
            // A debit computed from the old balance. Without @Version this UPDATE would erase the 10.00 debit.
            stale.setBalance(stale.balance().minus(Money.of("20.00", "EUR")), Instant.now());
        })).isInstanceOf(OptimisticLockingFailureException.class);

        AccountEntity end = accounts.findByAccountNumber(number).orElseThrow();
        assertThat(end.balance()).isEqualTo(start.balance().minus(Money.of("10.00", "EUR")));
        assertThat(end.getVersion()).isEqualTo(start.getVersion() + 1);
    }

    @Test
    void concurrentPaymentsFromOneAccountLoseNoUpdate() throws Exception {
        String debtor = DemoData.frenchIban(21);
        List<String> creditors = IntStream.rangeClosed(22, 29).mapToObj(DemoData::frenchIban).toList();
        Money debtorBefore = balance(debtor);
        Money creditorsBefore = total(creditors);
        double conflictsBefore = meters.counter("payments.booking.conflicts").count();
        int threads = 16;
        int perThread = 5;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Future<List<SubmissionResult>>> work = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            work.add(pool.submit(() -> {
                start.await();
                List<SubmissionResult> results = new ArrayList<>();
                for (int i = 0; i < perThread; i++) {
                    String creditor = creditors.get((thread * perThread + i) % creditors.size());
                    results.add(service.submit(TestIssuer.WRITER, "lock-" + UUID.randomUUID(), payment(debtor, creditor)));
                }
                return results;
            }));
        }
        List<SubmissionResult> results = new ArrayList<>();
        for (Future<List<SubmissionResult>> w : work) {
            results.addAll(w.get(120, TimeUnit.SECONDS));
        }
        pool.shutdown();

        long booked = results.stream().filter(r -> r.status() == 201).count();
        long waiting = results.stream().filter(r -> r.status() == 202).count();
        double conflicts = meters.counter("payments.booking.conflicts").count() - conflictsBefore;
        Money moved = Money.of(String.valueOf(booked), "EUR"); // 1.00 per booked payment

        assertThat(booked + waiting).isEqualTo(threads * perThread);
        // No lost update: the debtor lost exactly what was booked and the creditors gained exactly that.
        assertThat(balance(debtor)).isEqualTo(debtorBefore.minus(moved));
        assertThat(total(creditors)).isEqualTo(creditorsBefore.plus(moved));
        assertThat(conflicts).as("16 threads debiting one account collide at least once").isPositive();
        System.out.printf("RESULT optimistic locking: %d concurrent payments from one account -> %d booked, "
                        + "%d left VALIDATED, %.0f version conflicts caught and retried, balances exact%n",
                threads * perThread, booked, waiting, conflicts);
    }

    private Money balance(String accountNumber) {
        return accounts.findByAccountNumber(accountNumber).orElseThrow().balance();
    }

    private Money total(List<String> accountNumbers) {
        return accountNumbers.stream().map(this::balance).reduce(Money::plus).orElseThrow();
    }

    private static PaymentInstruction payment(String debtor, String creditor) {
        return new PaymentInstruction(
                new Party("Demo Customer", Iban.parse(debtor), new Bic(TestData.DEBTOR_BIC)),
                new Party("Demo Customer", Iban.parse(creditor), new Bic(TestData.DEBTOR_BIC)),
                Money.of("1.00", "EUR"), "optimistic locking test", null);
    }
}
