package com.example.payments.processing;

import com.example.ledger.model.Money;
import com.example.payments.config.DemoData;
import com.example.payments.domain.AccountEntity;
import com.example.payments.domain.AccountKind;
import com.example.payments.domain.AccountRepository;
import com.example.payments.domain.LedgerEntryEntity;
import com.example.payments.domain.LedgerEntryRepository;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentInstruction.Party;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.support.TestData;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Booking rules on H2. Each test runs in a transaction that is rolled back, so clearing the tables in
 * {@code @BeforeEach} does not disturb the other test classes that share the in-memory database.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("h2")
@Import(Booking.class)
class BookingTest {

    static final Instant NOW = Instant.parse("2026-12-09T09:00:00Z");
    static final String ALICE = TestData.DEBTOR_IBAN;          // EUR 1000.00
    static final String CAROL = DemoData.frenchIban(2);        // EUR 0.00, same bank
    static final String DOLLARS = DemoData.frenchIban(36);     // held in USD
    static final String NOT_HELD_HERE = DemoData.frenchIban(40);

    @Autowired
    Booking booking;
    @Autowired
    AccountRepository accounts;
    @Autowired
    LedgerEntryRepository entries;

    @BeforeEach
    void ledger() {
        entries.deleteAllInBatch();
        accounts.deleteAllInBatch();
        accounts.save(open(ALICE, "1000.00", "EUR", AccountKind.CUSTOMER));
        accounts.save(open(CAROL, "0.00", "EUR", AccountKind.CUSTOMER));
        accounts.save(open(DOLLARS, "500.00", "USD", AccountKind.CUSTOMER));
        accounts.save(open("CLEARINGEUR", "0.00", "EUR", AccountKind.CLEARING));
    }

    @Test
    void aPaymentBetweenTwoCustomersDebitsOneAndCreditsTheOther() {
        Payment payment = validated(ALICE, CAROL, "100.00", "EUR");

        booking.book(payment, NOW);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.BOOKED);
        assertThat(balance(ALICE)).isEqualTo(Money.of("900.00", "EUR"));
        assertThat(balance(CAROL)).isEqualTo(Money.of("100.00", "EUR"));
        List<LedgerEntryEntity> posted = entries.findByReferenceOrderByEntryRefAsc(payment.getId().toString());
        assertThat(posted).extracting(LedgerEntryEntity::getEntryRef)
                .containsExactly(payment.getId() + "-1", payment.getId() + "-2");
        assertThat(posted).extracting(LedgerEntryEntity::getAccountId).containsExactly(id(ALICE), id(CAROL));
        assertThat(posted).extracting(LedgerEntryEntity::getAmount).usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("-100.00"), new BigDecimal("100.00"));
    }

    @Test
    void aPaymentToAnotherBankGoesToTheClearingAccount() {
        Payment payment = validated(ALICE, TestData.CREDITOR_IBAN, "100.00", "EUR");

        booking.book(payment, NOW);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.BOOKED);
        assertThat(balance(ALICE)).isEqualTo(Money.of("900.00", "EUR"));
        assertThat(entries.findByReferenceOrderByEntryRefAsc(payment.getId().toString()))
                .extracting(LedgerEntryEntity::getAccountId).containsExactly(id(ALICE), id("CLEARINGEUR"));
        // The clearing balance row is left alone (hot account); its entries are the record.
        assertThat(balance("CLEARINGEUR")).isEqualTo(Money.of("0.00", "EUR"));
    }

    @Test
    void notEnoughMoneyIsAM04AndChangesNothing() {
        Payment payment = validated(ALICE, CAROL, "1000.01", "EUR");

        booking.book(payment, NOW);

        assertRejected(payment, "AM04: insufficient funds");
        assertThat(balance(ALICE)).isEqualTo(Money.of("1000.00", "EUR"));
        assertThat(balance(CAROL)).isEqualTo(Money.of("0.00", "EUR"));
    }

    @Test
    void aDebtorAccountThatIsNotHeldHereIsAC01() {
        Payment payment = validated(NOT_HELD_HERE, CAROL, "10.00", "EUR");

        booking.book(payment, NOW);

        assertRejected(payment, "AC01: debtor account is not held at this bank");
    }

    @Test
    void aDebtorAccountInAnotherCurrencyIsAM03() {
        Payment payment = validated(DOLLARS, CAROL, "10.00", "EUR");

        booking.book(payment, NOW);

        assertRejected(payment, "AM03: currency not allowed for this account");
    }

    @Test
    void aCreditorAccountInAnotherCurrencyIsAM03AndTheDebtorKeepsItsMoney() {
        Payment payment = validated(ALICE, DOLLARS, "10.00", "EUR");

        booking.book(payment, NOW);

        assertRejected(payment, "AM03: currency not allowed for this account");
        assertThat(balance(ALICE)).isEqualTo(Money.of("1000.00", "EUR"));
    }

    @Test
    void noClearingAccountForTheCurrencyIsAM03() {
        Payment payment = validated(DOLLARS, TestData.CREDITOR_IBAN, "10.00", "USD");

        booking.book(payment, NOW);

        assertRejected(payment, "AM03: currency not allowed for this account");
    }

    @Test
    void bookingIncrementsTheVersionOfTheAccountsItChanges() {
        long aliceBefore = accounts.findByAccountNumber(ALICE).orElseThrow().getVersion();

        booking.book(validated(ALICE, CAROL, "1.00", "EUR"), NOW);
        accounts.flush();

        assertThat(accounts.findByAccountNumber(ALICE).orElseThrow().getVersion()).isEqualTo(aliceBefore + 1);
    }

    private void assertRejected(Payment payment, String reason) {
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REJECTED);
        assertThat(payment.getStatusReason()).isEqualTo(reason);
        assertThat(entries.findByReferenceOrderByEntryRefAsc(payment.getId().toString())).isEmpty();
    }

    private Money balance(String accountNumber) {
        return accounts.findByAccountNumber(accountNumber).orElseThrow().balance();
    }

    private Long id(String accountNumber) {
        return accounts.findByAccountNumber(accountNumber).orElseThrow().getId();
    }

    private static AccountEntity open(String number, String amount, String currency, AccountKind kind) {
        return AccountEntity.open(number, "Test owner", kind, Money.of(amount, currency), NOW);
    }

    private static Payment validated(String debtor, String creditor, String amount, String currency) {
        PaymentInstruction instruction = new PaymentInstruction(
                new Party("Debtor", Iban.parse(debtor), new Bic(TestData.DEBTOR_BIC)),
                new Party("Creditor", Iban.parse(creditor), new Bic(TestData.CREDITOR_BIC)),
                Money.of(amount, currency), null, null);
        LocalDate today = LocalDate.of(2026, 12, 9);
        Payment payment = Payment.received(UUID.randomUUID(), "payments-client", instruction, today, today, "test", NOW);
        payment.markValidated(NOW);
        return payment;
    }
}
