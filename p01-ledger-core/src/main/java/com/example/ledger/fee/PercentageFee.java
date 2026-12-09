package com.example.ledger.fee;

import com.example.ledger.model.Money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * A share of the amount: a rate of 0.002 means 0.2 %.
 *
 * <p>The exact product is rounded once, to the currency's minor units, with HALF_EVEN ("banker's
 * rounding"). A tie such as 0.015 goes to the even neighbour (0.02) and 0.025 also goes to 0.02, so over
 * many fees the roundings cancel out instead of always pushing the total upwards, as HALF_UP would.
 * Which mode applies is a business decision; it is written here once, not scattered through the code.
 */
public record PercentageFee(BigDecimal rate) implements FeeCalculator {

    public PercentageFee {
        Objects.requireNonNull(rate, "rate must not be null");
        if (rate.signum() < 0 || rate.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("rate must be at least 0 and below 1 (100 %), got " + rate);
        }
    }

    /** {@code PercentageFee.of("0.001")} is 0.1 %. The rate is text for the same reason Money amounts are. */
    public static PercentageFee of(String rate) {
        return new PercentageFee(new BigDecimal(rate));
    }

    @Override
    public Money feeFor(Money amount) {
        return amount.multiply(rate, RoundingMode.HALF_EVEN);
    }
}
