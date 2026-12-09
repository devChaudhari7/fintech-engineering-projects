package com.example.payments.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** All IBANs here are synthetic (made-up bank codes) with correct check digits. */
class IbanTest {

    @ParameterizedTest
    @ValueSource(strings = {"FR7699999000010000000000115", "FR7699999000010000000004092", "DE59999999990000001001"})
    void acceptsValidIbans(String iban) {
        assertThat(Iban.problemWith(iban)).isNull();
        assertThat(Iban.mod97(iban)).isEqualTo(1);
    }

    @Test
    void acceptsThePrintedFormWithSpaces() {
        Iban iban = Iban.parse("FR76 9999 9000 0100 0000 0000 115");
        assertThat(iban.value()).isEqualTo("FR7699999000010000000000115");
        assertThat(iban.country()).isEqualTo("FR");
    }

    @Test
    void catchesASingleWrongDigit() {
        assertThat(Iban.problemWith("FR7699999000010000000000116")).contains("mod-97");
    }

    @Test
    void catchesTwoNeighbouringDigitsSwapped() {
        // ...0115 typed as ...0151. Mod 97 detects every swap of two neighbouring digits.
        assertThat(Iban.problemWith("FR7699999000010000000000151")).contains("mod-97");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "FR76999990000100000000001150 | an IBAN from FR has 27 characters, this one has 28",
            "DE5999999999000000100       | an IBAN from DE has 22 characters, this one has 21",
            "US64999990000100000000001   | IBANs from country code US are not accepted",
            "fr7699999000010000000000115 | 2 upper-case letters, 2 check digits",
            "FR7A99999000010000000000115 | 2 upper-case letters, 2 check digits",
            "FR76999990000100000000-0115 | 2 upper-case letters, 2 check digits",
            "FR76999                     | 2 upper-case letters, 2 check digits"})
    void explainsWhatIsWrong(String iban, String expectedReason) {
        assertThat(Iban.problemWith(iban)).contains(expectedReason);
    }

    @Test
    void theReasonNeverRepeatsTheIban() {
        assertThat(Iban.problemWith("FR7699999000010000000000116")).doesNotContain("99999");
    }

    @Test
    void refusesToBeBuiltInvalid() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Iban("FR7699999000010000000000116"));
        assertThatIllegalArgumentException().isThrownBy(() -> new Iban(null)).withMessage("IBAN is required");
    }

    @Test
    void logsOnlyCountryCheckDigitsAndTheLastFour() {
        Iban iban = new Iban("FR7699999000010000000000115");
        assertThat(iban.masked()).isEqualTo("FR76****0115");
        assertThat(iban).hasToString("FR76****0115");
        assertThat(Iban.mask("SHORT")).isEqualTo("****");
        assertThat(Iban.mask(null)).isEqualTo("****");
    }
}
