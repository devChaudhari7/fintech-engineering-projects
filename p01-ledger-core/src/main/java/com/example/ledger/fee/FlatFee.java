package com.example.ledger.fee;

import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.model.Money;

import java.util.Objects;

/** The same fee whatever the amount, for example EUR 0.20 per SEPA transfer. */
public record FlatFee(Money fee) implements FeeCalculator {

    public FlatFee {
        Objects.requireNonNull(fee, "fee must not be null");
        if (fee.isNegative()) {
            throw new IllegalArgumentException("fee must not be negative: " + fee);
        }
    }

    @Override
    public Money feeFor(Money amount) {
        if (!amount.currency().equals(fee.currency())) {
            // A EUR tariff applied to a JPY payment is a configuration bug: refuse loudly, never convert.
            throw new CurrencyMismatchException("flat fee is %s but the transfer is %s".formatted(fee, amount));
        }
        return fee;
    }
}
