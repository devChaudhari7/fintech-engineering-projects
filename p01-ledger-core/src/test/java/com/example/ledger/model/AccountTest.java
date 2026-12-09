package com.example.ledger.model;

import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.exception.ErrorCode;
import com.example.ledger.exception.InsufficientFundsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AccountTest {

    private static final AccountId ID = AccountId.of("100000000001");

    @Test
    void debitAndCreditReturnNewAccountsAndLeaveTheOriginalUnchanged() {
        Account original = Account.open(ID, eur("100.00"));

        Account afterDebit = original.debit(eur("30.00"));
        Account afterCredit = original.credit(eur("5.00"));

        assertThat(original.balance()).isEqualTo(eur("100.00"));
        assertThat(afterDebit.balance()).isEqualTo(eur("70.00"));
        assertThat(afterCredit.balance()).isEqualTo(eur("105.00"));
        assertThat(afterDebit.id()).isEqualTo(ID);
    }

    @Test
    void debitOfTheWholeBalanceLeavesExactlyZero() {
        assertThat(Account.open(ID, eur("100.00")).debit(eur("100.00")).balance()).isEqualTo(eur("0.00"));
    }

    @Test
    void debitOfOneCentTooMuchIsRefusedWithTheNumbers() {
        Account account = Account.open(ID, eur("10.00"));

        assertThatThrownBy(() -> account.debit(eur("10.01")))
                .isInstanceOfSatisfying(InsufficientFundsException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.INSUFFICIENT_FUNDS);
                    assertThat(e.accountId()).isEqualTo(ID);
                    assertThat(e.available()).isEqualTo(eur("10.00"));
                    assertThat(e.required()).isEqualTo(eur("10.01"));
                })
                .hasMessage("INSUFFICIENT_FUNDS: account ****0001 has EUR 10.00 but needs EUR 10.01");
    }

    @Test
    void anotherCurrencyIsRefused() {
        Account account = Account.open(ID, eur("10.00"));
        Money dollars = Money.of("1.00", "USD");

        assertThatThrownBy(() -> account.debit(dollars))
                .isInstanceOf(CurrencyMismatchException.class)
                .hasMessage("CURRENCY_MISMATCH: account ****0001 holds EUR, amount is USD 1.00");
        assertThatThrownBy(() -> account.credit(dollars)).isInstanceOf(CurrencyMismatchException.class);
    }

    @ParameterizedTest(name = "amount {0}")
    @ValueSource(strings = {"0.00", "-1.00"})
    void debitAndCreditOnlyMovePositiveAmounts(String amount) {
        Account account = Account.open(ID, eur("10.00"));

        assertThatIllegalArgumentException().isThrownBy(() -> account.debit(eur(amount)));
        assertThatIllegalArgumentException().isThrownBy(() -> account.credit(eur(amount)));
    }

    @Test
    void invariantsAreCheckedWhenTheAccountIsBuilt() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Account.open(ID, eur("-0.01")))
                .withMessageContaining("must not be negative");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Account(ID, Money.currency("USD"), eur("1.00")))
                .withMessageContaining("is in USD but its balance is EUR 1.00");
        assertThatNullPointerException().isThrownBy(() -> Account.open(null, eur("1.00")));
        assertThatNullPointerException().isThrownBy(() -> Account.open(ID, null));
    }

    private static Money eur(String amount) {
        return Money.of(amount, "EUR");
    }
}
