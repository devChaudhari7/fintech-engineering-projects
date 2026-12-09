package com.example.payments.domain;

import com.example.ledger.model.Money;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class PaymentTest {

    private static final Instant NOW = Instant.parse("2026-12-09T09:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 9);

    static PaymentInstruction instruction(String amount, String currency) {
        return new PaymentInstruction(
                new PaymentInstruction.Party("  Alice Martin ", Iban.parse("FR7699999000010000000000115"), new Bic("LEDGFRPPXXX")),
                new PaymentInstruction.Party("Bob Schmidt", Iban.parse("DE59999999990000001001"), new Bic("TESTDEFFXXX")),
                Money.of(amount, currency), "Invoice 42", null);
    }

    private static Payment received() {
        return Payment.received(UUID.randomUUID(), "client-a", instruction("125.5", "EUR"), TODAY, TODAY, "cid", NOW);
    }

    @Test
    void startsReceivedWithNormalisedValues() {
        Payment p = received();
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.RECEIVED);
        assertThat(p.getDebtorName()).isEqualTo("Alice Martin");
        assertThat(p.money()).isEqualTo(Money.of("125.50", "EUR"));
        assertThat(p.getVersion()).isNull(); // JPA sets 0 on insert
    }

    @Test
    void followsTheLifeCycle() {
        Payment p = received();
        p.markValidated(NOW.plusSeconds(1));
        p.markBooked(NOW.plusSeconds(2));
        assertThat(p.getStatus()).isEqualTo(PaymentStatus.BOOKED);
        assertThat(p.getUpdatedAt()).isEqualTo(NOW.plusSeconds(2));
    }

    @Test
    void refusesMovesTheLifeCycleDoesNotAllow() {
        Payment p = received();
        assertThatIllegalStateException().isThrownBy(() -> p.markBooked(NOW)).withMessageContaining("expected VALIDATED");
        p.reject("ACCOUNT_BLOCKED", NOW);
        assertThat(p.getStatusReason()).isEqualTo("ACCOUNT_BLOCKED");
        assertThatIllegalStateException().isThrownBy(() -> p.reject("AGAIN", NOW)).withMessageContaining("already REJECTED");
        assertThatIllegalStateException().isThrownBy(() -> p.markValidated(NOW));
    }

    @Test
    void anInstructionMustMoveMoneyBetweenTwoAccounts() {
        assertThatIllegalArgumentException().isThrownBy(() -> instruction("0", "EUR"));
        Iban same = Iban.parse("FR7699999000010000000000115");
        assertThatIllegalArgumentException().isThrownBy(() -> new PaymentInstruction(
                new PaymentInstruction.Party("A", same, new Bic("LEDGFRPPXXX")),
                new PaymentInstruction.Party("B", same, new Bic("LEDGFRPPXXX")),
                Money.of("1", "EUR"), null, null));
    }
}
