package com.example.payments.processing;

import com.example.ledger.model.Money;
import com.example.payments.config.DemoData;
import com.example.payments.domain.AccountRepository;
import com.example.payments.domain.LedgerEntryRepository;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentInstruction.Party;
import com.example.payments.domain.PaymentRepository;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.support.AbstractIntegrationIT;
import com.example.payments.support.StubCoreBanking;
import com.example.payments.support.TestData;
import com.example.payments.support.TestIssuer;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A payment left waiting (core banking did not answer) can be picked up by two workers at once: the
 * catch-up job and a client's retry, or the catch-up jobs of two servers. The row lock taken by
 * PaymentRepository.findForUpdate makes them take turns, so the payment is booked exactly once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("demo")
class CatchUpRaceIT extends AbstractIntegrationIT {

    @Autowired
    PaymentService service;
    @Autowired
    PaymentRepository payments;
    @Autowired
    LedgerEntryRepository entries;
    @Autowired
    AccountRepository accounts;

    @Test
    void eightWorkersAdvancingOneWaitingPaymentBookItExactlyOnce() throws Exception {
        String debtor = DemoData.frenchIban(30);
        String creditor = DemoData.frenchIban(31);
        Money debtorBefore = balance(debtor);
        StubCoreBanking coreBanking = StubCoreBanking.shared();

        SubmissionResult received;
        coreBanking.failAll(true); // core banking is down while the payment arrives
        try {
            received = service.submit(TestIssuer.WRITER, "catch-up-" + UUID.randomUUID(), payment(debtor, creditor));
        } finally {
            coreBanking.failAll(false);
        }
        assertThat(received.status()).isEqualTo(202);
        UUID id = received.paymentId();
        assertThat(payments.findById(id)).get().returns(PaymentStatus.RECEIVED, Payment::getStatus);

        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CyclicBarrier start = new CyclicBarrier(workers);
        List<Future<?>> work = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            work.add(pool.submit(() -> {
                start.await();
                service.advance(id);
                return null;
            }));
        }
        for (Future<?> w : work) {
            w.get(60, TimeUnit.SECONDS); // rethrows if any worker failed
        }
        pool.shutdown();

        assertThat(payments.findById(id)).get().returns(PaymentStatus.BOOKED, Payment::getStatus);
        assertThat(entries.findByReferenceOrderByEntryRefAsc(id.toString())).hasSize(2);
        assertThat(balance(debtor)).isEqualTo(debtorBefore.minus(Money.of("7.00", "EUR")));
        System.out.printf("RESULT catch-up race: %d workers advanced one waiting payment at once -> booked once, "
                + "2 ledger entries, debtor debited once%n", workers);
    }

    private Money balance(String accountNumber) {
        return accounts.findByAccountNumber(accountNumber).orElseThrow().balance();
    }

    private static PaymentInstruction payment(String debtor, String creditor) {
        return new PaymentInstruction(
                new Party("Demo Customer", Iban.parse(debtor), new Bic(TestData.DEBTOR_BIC)),
                new Party("Demo Customer", Iban.parse(creditor), new Bic(TestData.DEBTOR_BIC)),
                Money.of("7.00", "EUR"), "catch-up race test", null);
    }
}
