package com.example.payments.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** Synthetic BICs: LEDG and TEST are made-up institution codes. */
class BicTest {

    @ParameterizedTest
    @ValueSource(strings = {"LEDGFRPPXXX", "TESTDEFF", "TESTDEFF500", "LEDGXKPR"})
    void acceptsValidBics(String bic) {
        assertThat(Bic.problemWith(bic)).isNull();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "LEDGFRPP12  | must be 8 or 11 characters",
            "LEDGFRP     | must be 8 or 11 characters",
            "ledgfrppxxx | must be 8 or 11 characters",
            "LED1FRPPXXX | must be 8 or 11 characters",
            "LEDGZZPPXXX | country code ZZ is not an ISO 3166 country"})
    void explainsWhatIsWrong(String bic, String expectedReason) {
        assertThat(Bic.problemWith(bic)).contains(expectedReason);
    }

    @Test
    void refusesToBeBuiltInvalid() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Bic(null)).withMessage("BIC is required");
        assertThatIllegalArgumentException().isThrownBy(() -> new Bic("LEDG"));
    }
}
