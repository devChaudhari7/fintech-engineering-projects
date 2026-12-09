package com.example.ledger.model;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * An account number, such as "100000000017".
 *
 * <p>Two jobs beyond holding a String:
 * <ol>
 *   <li>It is {@link Comparable}. TransferService locks accounts in this order, which is the rule that
 *       makes deadlock impossible (see {@code AccountLocks}).</li>
 *   <li>{@link #toString()} returns the MASKED number, "****0017". Account numbers are personal data,
 *       and logs are copied to many systems and kept for years. If anyone logs an AccountId by accident
 *       (in a log line, an exception message or another record's toString), only the last four characters
 *       appear. Code that truly needs the full number has to ask for it with {@link #value()}.</li>
 * </ol>
 */
public record AccountId(String value) implements Comparable<AccountId> {

    /**
     * Upper-case letters and digits, 1 to 34 characters (34 is the longest IBAN). Refusing everything else,
     * such as a line break, also means an account id can never forge an extra line in a log file.
     */
    private static final Pattern FORMAT = Pattern.compile("[A-Z0-9]{1,34}");
    private static final int VISIBLE_CHARS = 4;
    private static final String MASK = "****";

    public AccountId {
        Objects.requireNonNull(value, "account id must not be null");
        if (!FORMAT.matcher(value).matches()) {
            // The rejected value is not echoed: it might be a real account number in the wrong format.
            throw new IllegalArgumentException("account id must be 1-34 upper-case letters or digits");
        }
    }

    public static AccountId of(String value) {
        return new AccountId(value);
    }

    /** "****" plus the last four characters. The mask has a fixed width, so even the length stays hidden. */
    public String masked() {
        return value.length() <= VISIBLE_CHARS ? MASK : MASK + value.substring(value.length() - VISIBLE_CHARS);
    }

    @Override
    public String toString() {
        return masked();
    }

    @Override
    public int compareTo(AccountId other) {
        return value.compareTo(other.value);
    }
}
