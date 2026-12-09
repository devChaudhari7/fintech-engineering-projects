package com.example.payments.idempotency;

import com.example.ledger.model.Money;
import com.example.payments.config.DemoData;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentInstruction.Party;
import com.example.payments.support.TestData;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RequestFingerprintTest {

    @Test
    void theFingerprintIsOfTheMeaningNotOfTheSpelling() {
        String spaced = RequestFingerprint.of(payment(" Alice Martin ", TestData.DEBTOR_IBAN_PRINTED, "125.5", null, null));
        String compact = RequestFingerprint.of(payment("Alice Martin", TestData.DEBTOR_IBAN, "125.50", null, null));

        assertThat(spaced).isEqualTo(compact).matches("[0-9a-f]{64}");
    }

    @Test
    void anyDifferenceInThePaymentChangesIt() {
        String base = RequestFingerprint.of(payment("Alice Martin", TestData.DEBTOR_IBAN, "125.50", null, null));

        List<String> others = List.of(
                RequestFingerprint.of(payment("Alice Martin", TestData.DEBTOR_IBAN, "125.51", null, null)),
                RequestFingerprint.of(payment("Alice Marti", TestData.DEBTOR_IBAN, "125.50", null, null)),
                RequestFingerprint.of(payment("Alice Martin", DemoData.frenchIban(2), "125.50", null, null)),
                RequestFingerprint.of(payment("Alice Martin", TestData.DEBTOR_IBAN, "125.50", "Invoice 7", null)),
                RequestFingerprint.of(payment("Alice Martin", TestData.DEBTOR_IBAN, "125.50", null,
                        LocalDate.of(2026, 12, 10))));

        assertThat(others).doesNotContain(base).doesNotHaveDuplicates();
    }

    private static PaymentInstruction payment(String debtorName, String debtorIban, String amount, String remittance,
                                              LocalDate date) {
        return new PaymentInstruction(
                new Party(debtorName, Iban.parse(debtorIban), new Bic(TestData.DEBTOR_BIC)),
                new Party("Bob Schmidt", Iban.parse(TestData.CREDITOR_IBAN), new Bic(TestData.CREDITOR_BIC)),
                Money.of(amount, "EUR"), remittance, date);
    }
}
