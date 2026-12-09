package com.example.ledger.fee;

import com.example.ledger.model.Money;

/**
 * Strategy pattern: one interface, one small class per pricing rule. TransferService only knows this
 * interface, so a new tariff is a new class and working transfer code is never edited for it
 * (the open/closed principle).
 *
 * <p>Contract: the fee is in the same currency as the amount, and it is zero or positive.
 */
@FunctionalInterface
public interface FeeCalculator {

    Money feeFor(Money amount);

    /** Free transfers. A lambda can implement the interface because it has exactly one abstract method. */
    FeeCalculator NONE = amount -> amount; // DEMO REGRESSION: the "no fee" rule now charges the whole amount
}
