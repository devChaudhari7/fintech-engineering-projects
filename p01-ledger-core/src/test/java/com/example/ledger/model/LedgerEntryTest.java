package com.example.ledger.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class LedgerEntryTest {

    private static final AccountId ID = AccountId.of("100000000001");
    private static final Instant NOW = Instant.parse("2026-12-09T10:15:30Z");
    private static final Money ONE_EURO = Money.of("1.00", "EUR");

    @Test
    void negativeAmountsAreDebitsAndPositiveAmountsAreCredits() {
        assertThat(new LedgerEntry("E1", ID, ONE_EURO.negate(), NOW, "T1").isDebit()).isTrue();
        assertThat(new LedgerEntry("E2", ID, ONE_EURO, NOW, "T1").isDebit()).isFalse();
    }

    @Test
    void anEntryMustMoveMoney() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LedgerEntry("E1", ID, Money.of("0.00", "EUR"), NOW, "T1"))
                .withMessageContaining("the amount is zero");
    }

    @ParameterizedTest(name = "\"{0}\"")
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void idAndReferenceAreRequired(String blank) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LedgerEntry(blank, ID, ONE_EURO, NOW, "T1"))
                .withMessage("id must not be blank");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LedgerEntry("E1", ID, ONE_EURO, NOW, blank))
                .withMessage("reference must not be blank");
    }

    @Test
    void accountAmountAndTimestampAreRequired() {
        assertThatNullPointerException().isThrownBy(() -> new LedgerEntry("E1", null, ONE_EURO, NOW, "T1"));
        assertThatNullPointerException().isThrownBy(() -> new LedgerEntry("E1", ID, null, NOW, "T1"));
        assertThatNullPointerException().isThrownBy(() -> new LedgerEntry("E1", ID, ONE_EURO, null, "T1"));
    }
}
