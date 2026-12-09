package com.example.ledger.model;

import java.time.Instant;
import java.util.Objects;

/**
 * One line of the ledger: "this account changed by this amount, at this time, because of this reference".
 *
 * <p>The amount is signed: negative is a debit (money out), positive is a credit (money in). Every
 * transfer writes entries that add up to zero, because money leaves one account and arrives in another.
 * That is double-entry bookkeeping, and it is why the total money in the system cannot change.
 *
 * <p>The ledger is append-only: a wrong posting is corrected with a new, opposite entry, never by editing
 * or deleting the old one, so the full history can always be audited.
 */
public record LedgerEntry(String id, AccountId accountId, Money amount, Instant timestamp, String reference) {

    public LedgerEntry {
        requireText(id, "id");
        Objects.requireNonNull(accountId, "accountId must not be null");
        Objects.requireNonNull(amount, "amount must not be null");
        Objects.requireNonNull(timestamp, "timestamp must not be null");
        requireText(reference, "reference");
        if (amount.isZero()) {
            throw new IllegalArgumentException("a ledger entry must move money; the amount is zero");
        }
    }

    public boolean isDebit() {
        return amount.isNegative();
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
