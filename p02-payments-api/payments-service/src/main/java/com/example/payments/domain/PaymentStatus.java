package com.example.payments.domain;

/**
 * Where a payment is in its life. Only these moves are allowed:
 * <pre>
 *   RECEIVED ──► VALIDATED ──► BOOKED
 *      │             │
 *      └─────────────┴──────► REJECTED
 * </pre>
 * <ul>
 *   <li>RECEIVED: stored; our own checks passed; core banking has not confirmed the debtor account yet.</li>
 *   <li>VALIDATED: core banking says the debtor account is open; waiting for its execution date.</li>
 *   <li>BOOKED: the ledger entries are written. Final.</li>
 *   <li>REJECTED: a business rule failed, or the payment was still unfinished at end of day. Final.</li>
 * </ul>
 */
public enum PaymentStatus {
    RECEIVED,
    VALIDATED,
    BOOKED,
    REJECTED;

    public boolean isFinal() {
        return this == BOOKED || this == REJECTED;
    }
}
