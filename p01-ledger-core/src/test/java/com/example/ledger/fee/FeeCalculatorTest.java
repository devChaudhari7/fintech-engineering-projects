package com.example.ledger.fee;

import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.model.Money;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeeCalculatorTest {

    @Test
    void noneChargesNothing() {
        assertThat(FeeCalculator.NONE.feeFor(eur("123.45"))).isEqualTo(eur("0.00"));
        assertThat(FeeCalculator.NONE.feeFor(Money.of("500", "JPY"))).isEqualTo(Money.of("0", "JPY"));
    }

    @Nested
    class Flat {

        private final FlatFee fee = new FlatFee(eur("0.20"));

        @ParameterizedTest(name = "amount {0}")
        @ValueSource(strings = {"0.01", "1000.00", "9999999999999999.99"})
        void sameFeeWhateverTheAmount(String amount) {
            assertThat(fee.feeFor(eur(amount))).isEqualTo(eur("0.20"));
        }

        @Test
        void aTransferInAnotherCurrencyIsAConfigurationError() {
            assertThatThrownBy(() -> fee.feeFor(Money.of("100", "JPY")))
                    .isInstanceOf(CurrencyMismatchException.class)
                    .hasMessageContaining("flat fee is EUR 0.20 but the transfer is JPY 100");
        }

        @Test
        void aNegativeFeeIsRefused() {
            assertThatIllegalArgumentException().isThrownBy(() -> new FlatFee(eur("-0.01")));
        }
    }

    @Nested
    class Percentage {

        @ParameterizedTest(name = "{1} x {0} = {2}")
        @CsvSource({
                "0.001, 1000.00, 1.00",
                "0.001, 0.01,    0.00",   // tiny amount: the fee rounds to zero
                "0.005, 3.00,    0.02",   // exactly 0.015, a tie: HALF_EVEN picks the even neighbour 0.02
                "0.005, 5.00,    0.02",   // exactly 0.025, a tie: HALF_EVEN rounds DOWN to 0.02 (HALF_UP: 0.03)
                "0.005, 5.02,    0.03",   // 0.0251 is past the halfway point: rounds up
                "0,     5000.00, 0.00"
        })
        void feeIsRoundedOnceWithHalfEven(String rate, String amount, String expected) {
            assertThat(PercentageFee.of(rate).feeFor(eur(amount))).isEqualTo(eur(expected));
        }

        @Test
        void roundsToTheMinorUnitsOfTheTransferCurrency() {
            PercentageFee tenthOfAPercent = PercentageFee.of("0.001");

            assertThat(tenthOfAPercent.feeFor(Money.of("1500", "JPY"))).isEqualTo(Money.of("2", "JPY"));  // 1.5 -> 2
            assertThat(tenthOfAPercent.feeFor(Money.of("2500", "JPY"))).isEqualTo(Money.of("2", "JPY"));  // 2.5 -> 2
            assertThat(tenthOfAPercent.feeFor(Money.of("1234.567", "BHD"))).isEqualTo(Money.of("1.235", "BHD"));
        }

        @ParameterizedTest(name = "rate {0}")
        @ValueSource(strings = {"-0.001", "1", "1.5"})
        void ratesOutsideZeroToOneHundredPercentAreRefused(String rate) {
            assertThatIllegalArgumentException().isThrownBy(() -> PercentageFee.of(rate));
        }
    }

    @Nested
    class Tiered {

        // The chapter's SWIFT tariff (0.1 %, minimum 15.00, maximum 80.00) expressed as tiers.
        private final TieredFee swift = new TieredFee(List.of(
                new TieredFee.Tier(eur("15000.00"), new FlatFee(eur("15.00"))),
                new TieredFee.Tier(eur("80000.00"), PercentageFee.of("0.001"))),
                new FlatFee(eur("80.00")));

        @ParameterizedTest(name = "amount {0} -> fee {1}")
        @CsvSource({
                "5000.00,   15.00",   // first tier: the minimum
                "15000.00,  15.00",   // exactly on a bound: belongs to the lower tier
                "15000.01,  15.00",   // one cent above: 0.1 % = 15.00001 -> 15.00
                "40000.00,  40.00",   // middle tier: 0.1 %
                "80000.00,  80.00",   // upper bound of the percentage tier
                "80000.01,  80.00",   // above every tier: the maximum
                "200000.00, 80.00"
        })
        void reproducesTheChapterSwiftExample(String amount, String expected) {
            assertThat(swift.feeFor(eur(amount))).isEqualTo(eur(expected));
        }

        @Test
        void boundsMustStrictlyIncrease() {
            List<TieredFee.Tier> sameBoundTwice = List.of(
                    new TieredFee.Tier(eur("100.00"), FeeCalculator.NONE),
                    new TieredFee.Tier(eur("100.00"), FeeCalculator.NONE));

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> new TieredFee(sameBoundTwice, FeeCalculator.NONE))
                    .withMessageContaining("must strictly increase");
        }

        @Test
        void atLeastOneTierAndPositiveBoundsAreRequired() {
            assertThatIllegalArgumentException().isThrownBy(() -> new TieredFee(List.of(), FeeCalculator.NONE));
            assertThatIllegalArgumentException().isThrownBy(() -> new TieredFee.Tier(eur("0.00"), FeeCalculator.NONE));
        }

        @Test
        void boundsInMixedCurrenciesAreRefused() {
            List<TieredFee.Tier> mixed = List.of(
                    new TieredFee.Tier(eur("100.00"), FeeCalculator.NONE),
                    new TieredFee.Tier(Money.of("200.00", "USD"), FeeCalculator.NONE));

            assertThatThrownBy(() -> new TieredFee(mixed, FeeCalculator.NONE))
                    .isInstanceOf(CurrencyMismatchException.class);
        }

        @Test
        void aTransferInAnotherCurrencyIsRefused() {
            assertThatThrownBy(() -> swift.feeFor(Money.of("100.00", "USD")))
                    .isInstanceOf(CurrencyMismatchException.class);
        }

        @Test
        void tiersAreCopiedSoTheCallerCannotChangeThemLater() {
            List<TieredFee.Tier> tiers = new ArrayList<>(List.of(new TieredFee.Tier(eur("100.00"), FeeCalculator.NONE)));
            TieredFee fee = new TieredFee(tiers, FeeCalculator.NONE);

            tiers.clear();

            assertThat(fee.tiers()).hasSize(1);
        }
    }

    private static Money eur(String amount) {
        return Money.of(amount, "EUR");
    }
}
