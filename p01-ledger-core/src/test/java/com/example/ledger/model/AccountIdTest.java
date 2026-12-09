package com.example.ledger.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class AccountIdTest {

    @ParameterizedTest(name = "{0} is shown as {1}")
    @CsvSource({
            "100000000017,                ****0017",
            "FR7630006000011234567890189, ****0189",
            "12345,                       ****2345",
            "1234,                        ****",      // four characters or fewer: hide them all
            "7,                           ****"
    })
    void onlyTheLastFourCharactersAreEverShown(String raw, String expected) {
        AccountId id = AccountId.of(raw);

        assertThat(id.masked()).isEqualTo(expected);
        assertThat(id).hasToString(expected);
        assertThat(id.toString()).doesNotContain(raw);
    }

    @Test
    void recordsAndMessagesThatContainAnAccountIdPrintItMasked() {
        AccountId id = AccountId.of("100000000017");
        Account account = Account.open(id, Money.of("1.00", "EUR"));

        assertThat(account.toString()).contains("****0017").doesNotContain("100000000017");
        assertThat("transfer from " + id).isEqualTo("transfer from ****0017");
    }

    @Test
    void valueGivesTheFullNumberToCodeThatAsksForIt() {
        assertThat(AccountId.of("100000000017").value()).isEqualTo("100000000017");
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"", " ", "abc123", "1000 0001", "ACC-1", "100\n2026-12-09 INFO forged line",
            "12345678901234567890123456789012345"}) // the last one is 35 characters
    void invalidFormatsAreRejectedWithoutEchoingTheInput(String raw) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> AccountId.of(raw))
                .withMessage("account id must be 1-34 upper-case letters or digits");
    }

    @Test
    void nullIsRejected() {
        assertThatNullPointerException().isThrownBy(() -> AccountId.of(null));
    }

    @Test
    void accountIdsSortByAccountNumber() {
        List<AccountId> sorted = Stream.of("300", "100", "200").map(AccountId::of).sorted().toList();

        assertThat(sorted).extracting(AccountId::value).containsExactly("100", "200", "300");
        assertThat(AccountId.of("100")).isEqualByComparingTo(AccountId.of("100"));
    }
}
