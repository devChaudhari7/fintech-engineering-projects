package com.example.ledger.model;

import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.exception.InsufficientFundsException;

import java.util.Currency;
import java.util.Objects;

/**
 * A customer account or an internal account such as the fee account.
 *
 * <p>Immutable: {@link #debit} and {@link #credit} return a NEW Account and leave this one unchanged; the
 * repository then stores the new version. Immutable objects are automatically thread-safe, because no
 * thread can ever see one change under its feet.
 *
 * <p>Invariants, checked in the constructor so that no code path can break them: the balance is in the
 * account's currency, and it is never negative (this project has no overdrafts).
 */
public record Account(AccountId id, Currency currency, Money balance) {

    public Account {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(balance, "balance must not be null");
        if (!balance.currency().equals(currency)) {
            throw new IllegalArgumentException(
                    "account %s is in %s but its balance is %s".formatted(id, currency, balance));
        }
        if (balance.isNegative()) {
            throw new IllegalArgumentException("account %s balance must not be negative: %s".formatted(id, balance));
        }
    }

    /** Opens an account in the currency of its opening balance. */
    public static Account open(AccountId id, Money openingBalance) {
        Objects.requireNonNull(openingBalance, "openingBalance must not be null");
        return new Account(id, openingBalance.currency(), openingBalance);
    }

    /** Takes money out. Refuses another currency, and refuses to go below zero. */
    public Account debit(Money amount) {
        requireUsable(amount);
        if (balance.isLessThan(amount)) {
            throw new InsufficientFundsException(id, balance, amount);
        }
        return new Account(id, currency, balance.minus(amount));
    }

    /** Puts money in. Refuses another currency. */
    public Account credit(Money amount) {
        requireUsable(amount);
        return new Account(id, currency, balance.plus(amount));
    }

    private void requireUsable(Money amount) {
        Objects.requireNonNull(amount, "amount must not be null");
        if (!amount.currency().equals(currency)) {
            throw new CurrencyMismatchException(
                    "account %s holds %s, amount is %s".formatted(id, currency.getCurrencyCode(), amount));
        }
        if (!amount.isPositive()) {
            // Debit and credit move a positive quantity; the direction is in the method name.
            throw new IllegalArgumentException("debit or credit amount must be positive, got " + amount);
        }
    }
}
