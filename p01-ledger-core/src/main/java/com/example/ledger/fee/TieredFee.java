package com.example.ledger.fee;

import com.example.ledger.model.Money;

import java.util.List;
import java.util.Objects;

/**
 * Band pricing: the size of the transfer decides which calculator applies.
 *
 * <p>Tiers are checked in ascending order. The first tier whose {@code upTo} is greater than or equal to
 * the amount wins (the bound itself belongs to that tier), and anything above the last bound uses
 * {@code aboveAllTiers}. Each tier holds any FeeCalculator (flat, percentage, even another TieredFee),
 * which is the Composite pattern: small rules combined into a bigger one with the same interface.
 *
 * <p>Example: the chapter's SWIFT tariff "0.1 %, at least 15, at most 80" written as tiers is
 * "up to 15,000: flat 15; up to 80,000: 0.1 %; above that: flat 80".
 */
public record TieredFee(List<Tier> tiers, FeeCalculator aboveAllTiers) implements FeeCalculator {

    /** Amounts up to and including {@code upTo} are priced by {@code calculator}. */
    public record Tier(Money upTo, FeeCalculator calculator) {
        public Tier {
            Objects.requireNonNull(upTo, "upTo must not be null");
            Objects.requireNonNull(calculator, "calculator must not be null");
            if (!upTo.isPositive()) {
                throw new IllegalArgumentException("tier bound must be positive: " + upTo);
            }
        }
    }

    public TieredFee {
        Objects.requireNonNull(aboveAllTiers, "aboveAllTiers must not be null");
        // Defensive copy: whoever built the list cannot change our tiers afterwards. List.copyOf also
        // refuses a null list or null elements.
        tiers = List.copyOf(tiers);
        if (tiers.isEmpty()) {
            throw new IllegalArgumentException("at least one tier is required");
        }
        for (int i = 1; i < tiers.size(); i++) {
            Money previous = tiers.get(i - 1).upTo();
            Money current = tiers.get(i).upTo();
            // isGreaterThan also refuses bounds in mixed currencies (CurrencyMismatchException).
            if (!current.isGreaterThan(previous)) {
                throw new IllegalArgumentException(
                        "tier bounds must strictly increase: %s then %s".formatted(previous, current));
            }
        }
    }

    @Override
    public Money feeFor(Money amount) {
        for (Tier tier : tiers) {
            // "not greater than" means "less than or equal to", so an amount exactly on a bound uses that tier.
            if (!amount.isGreaterThan(tier.upTo())) {
                return tier.calculator().feeFor(amount);
            }
        }
        return aboveAllTiers.feeFor(amount);
    }
}
