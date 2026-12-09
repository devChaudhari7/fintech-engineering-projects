package com.example.ledger.model;

import com.example.ledger.exception.CurrencyMismatchException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MoneyTest {

    @ParameterizedTest(name = "{0} {1} is stored as {2}")
    @CsvSource({
            "10,     EUR, 10.00",
            "10.5,   EUR, 10.50",
            "0,      EUR, 0.00",
            "-5.25,  EUR, -5.25",     // signed: a debit in the ledger is negative
            "1500,   JPY, 1500",      // the yen has no minor unit
            "1.234,  BHD, 1.234",     // the Bahraini dinar has three
            "1E+3,   EUR, 1000.00"    // scientific notation is fine when the value is exact
    })
    void validAmountsAreNormalisedToTheCurrencyMinorUnits(String amount, String currency, String stored) {
        Money money = Money.of(amount, currency);

        // isEqualTo on a BigDecimal uses equals(), which checks the scale too: 10.00, not 10 or 10.0
        assertThat(money.amount()).isEqualTo(new BigDecimal(stored));
        assertThat(money.amount().scale()).isEqualTo(Currency.getInstance(currency).getDefaultFractionDigits());
    }

    @ParameterizedTest(name = "{0} {1} is rejected (max {2} decimals)")
    @CsvSource({
            "10.001, EUR, 2",   // would need rounding
            "10.500, EUR, 2",   // exact, but typed with 3 decimals: the strict rule refuses it as well
            "0.000,  EUR, 2",
            "1.5,    JPY, 0",
            "1.2345, BHD, 3"
    })
    void amountsWithMoreDecimalsThanTheCurrencyAllowsAreRejected(String amount, String currency, int allowed) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Money.of(amount, currency))
                .withMessage("%s allows at most %d decimal place(s), got %s", currency, allowed, amount);
    }

    @ParameterizedTest(name = "{0} {1} fits in 18 digits")
    @CsvSource({
            "9999999999999999.99,  EUR",   // the largest EUR amount: 16 digits + 2 decimals
            "-9999999999999999.99, EUR",
            "999999999999999999,   JPY",   // 18 digits, none after the point
            "999999999999999.999,  BHD"
    })
    void largestAmountsAreAccepted(String amount, String currency) {
        assertThat(Money.of(amount, currency).amount()).isEqualByComparingTo(amount);
    }

    @ParameterizedTest(name = "{0} {1} is one digit too many")
    @CsvSource({
            "10000000000000000.00, EUR",
            "10000000000000000,    EUR",   // 17 integer digits + the 2 minor units EUR always has
            "1000000000000000000,  JPY",
            "1000000000000000.000, BHD"
    })
    void oneDigitMoreIsRejected(String amount, String currency) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Money.of(amount, currency))
                .withMessageContaining("more than 18 digits");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"1E+1000000000", "-1E+999999999", "1E-1000000000"})
    @Timeout(2) // seconds: proves the check runs before any billion-digit number is built
    void hostileExponentsAreRejectedImmediately(String amount) {
        assertThatIllegalArgumentException().isThrownBy(() -> Money.of(amount, "EUR"));
    }

    @Test
    void textLongerThanFortyCharactersIsNotEvenParsed() {
        String fortyOneDigits = "1".repeat(41);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Money.of(fortyOneDigits, "EUR"))
                .withMessageContaining("longer than 40 characters");
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"", "abc", "1,000.00", "10.00 EUR", "0x10"})
    void textThatIsNotADecimalNumberIsRejected(String amount) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Money.of(amount, "EUR"))
                .withMessageContaining("not a decimal number");
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"XYZ", "eur", "EURO", ""})
    void unknownCurrencyCodesAreRejected(String code) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Money.of("1.00", code))
                .withMessageContaining("not an ISO-4217 currency code");
    }

    @Test
    void currenciesWithoutAMinorUnitAreRejected() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Money.of("1", "XAU")) // gold
                .withMessageContaining("has no minor unit");
    }

    @Test
    void nullsAreRejected() {
        Currency eur = Money.currency("EUR");
        assertThatNullPointerException().isThrownBy(() -> new Money(null, eur));
        assertThatNullPointerException().isThrownBy(() -> new Money(BigDecimal.ONE, null));
        assertThatNullPointerException().isThrownBy(() -> Money.of(null, "EUR"));
        assertThatNullPointerException().isThrownBy(() -> Money.of("1.00", null));
    }

    @Test
    void additionIsExactWhereDoubleIsNot() {
        assertThat(0.1 + 0.2).isNotEqualTo(0.3); // 0.30000000000000004: the reason Money never uses double
        assertThat(eur("0.10").plus(eur("0.20"))).isEqualTo(eur("0.30"));
    }

    @Test
    void veryLargeAmountsStayExact() {
        assertThat(eur("9999999999999998.99").plus(eur("1.00"))).isEqualTo(eur("9999999999999999.99"));
        // A double cannot even hold this amount: the nearest double is 10000000000000000, so the cents are
        // gone before any arithmetic happens.
        assertThat(new BigDecimal(9999999999999999.99d)).isNotEqualByComparingTo("9999999999999999.99");
    }

    @Test
    void aSumBeyondEighteenDigitsIsRefusedInsteadOfOverflowing() {
        Money largest = eur("9999999999999999.99");
        assertThatIllegalArgumentException().isThrownBy(() -> largest.plus(eur("0.01")));
    }

    @Test
    void minusAndNegateKeepTheSign() {
        assertThat(eur("5.00").minus(eur("7.50"))).isEqualTo(eur("-2.50"));
        assertThat(eur("2.50").negate()).isEqualTo(eur("-2.50"));
        assertThat(eur("-2.50").negate()).isEqualTo(eur("2.50"));
    }

    @Test
    void mixingCurrenciesIsRefused() {
        Money euros = eur("1.00");
        Money dollars = Money.of("1.00", "USD");

        assertThatThrownBy(() -> euros.plus(dollars))
                .isInstanceOf(CurrencyMismatchException.class)
                .hasMessage("CURRENCY_MISMATCH: cannot combine EUR 1.00 with USD 1.00");
        assertThatThrownBy(() -> euros.minus(dollars)).isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> euros.isLessThan(dollars)).isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> euros.isGreaterThan(dollars)).isInstanceOf(CurrencyMismatchException.class);
    }

    @Test
    void equalsComparesValuesNotHowManyZerosWereTyped() {
        // Plain BigDecimal: 2.5 and 2.50 are NOT equal(), a classic source of bugs in maps and sets.
        assertThat(new BigDecimal("2.5")).isNotEqualTo(new BigDecimal("2.50"));
        // Money normalised both to 2.50, so equals and hashCode behave like values.
        assertThat(eur("2.5")).isEqualTo(eur("2.50")).hasSameHashCodeAs(eur("2.50"));
        assertThat(eur("2.50")).isNotEqualTo(Money.of("2.50", "USD"));
    }

    @Test
    void multiplyRoundsOnceWithTheRequestedMode() {
        Money amount = eur("2.50");
        BigDecimal onePercent = new BigDecimal("0.01"); // exact result 0.025: a tie between 0.02 and 0.03

        assertThat(amount.multiply(onePercent, RoundingMode.HALF_EVEN)).isEqualTo(eur("0.02")); // to the even neighbour
        assertThat(amount.multiply(onePercent, RoundingMode.HALF_UP)).isEqualTo(eur("0.03"));   // school rounding
    }

    @Test
    void comparisonsAndSignChecks() {
        assertThat(eur("1.00").isLessThan(eur("1.01"))).isTrue();
        assertThat(eur("1.01").isGreaterThan(eur("1.00"))).isTrue();
        assertThat(eur("1.00").isGreaterThan(eur("1.00"))).isFalse();
        assertThat(eur("0.00").isZero()).isTrue();
        assertThat(eur("0.01").isPositive()).isTrue();
        assertThat(eur("-0.01").isNegative()).isTrue();
    }

    @Test
    void factoriesAndToString() {
        assertThat(Money.ofMinor(1050, Money.currency("EUR"))).isEqualTo(eur("10.50"));
        assertThat(Money.ofMinor(1050, Money.currency("JPY"))).isEqualTo(Money.of("1050", "JPY"));
        assertThat(Money.zero(Money.currency("BHD")).amount()).isEqualTo(new BigDecimal("0.000"));
        assertThat(eur("10.5")).hasToString("EUR 10.50");
        assertThat(eur("-0.01")).hasToString("EUR -0.01");
    }

    private static Money eur(String amount) {
        return Money.of(amount, "EUR");
    }
}
