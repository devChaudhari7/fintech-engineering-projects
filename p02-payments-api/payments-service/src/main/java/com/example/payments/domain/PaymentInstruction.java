package com.example.payments.domain;

import com.example.ledger.model.Money;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;

import java.time.LocalDate;
import java.util.Objects;

/**
 * A payment order after validation, in normalised form: IBANs without spaces, the amount as Project 1
 * {@link Money} (so "10.5" and "10.50" EUR are the same value), names without surrounding spaces.
 *
 * <p>The HTTP layer turns the JSON into this object once; everything after it works with typed values
 * that are valid by construction, instead of re-checking strings.
 *
 * @param requestedExecutionDate null means "as soon as possible"
 */
public record PaymentInstruction(Party debtor,
                                 Party creditor,
                                 Money amount,
                                 String remittanceInformation,
                                 LocalDate requestedExecutionDate) {

    public PaymentInstruction {
        Objects.requireNonNull(debtor, "debtor must not be null");
        Objects.requireNonNull(creditor, "creditor must not be null");
        Objects.requireNonNull(amount, "amount must not be null");
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("amount must be greater than zero");
        }
        if (debtor.iban().equals(creditor.iban())) {
            throw new IllegalArgumentException("debtor and creditor accounts must differ");
        }
    }

    public record Party(String name, Iban iban, Bic bic) {

        public Party {
            Objects.requireNonNull(name, "name must not be null");
            Objects.requireNonNull(iban, "iban must not be null");
            Objects.requireNonNull(bic, "bic must not be null");
            name = name.strip();
        }
    }
}
