package com.example.payments.corebanking;

/** What core banking says about an account. UNKNOWN: it does not know the account (HTTP 404). */
public enum AccountStatus {
    OPEN,
    BLOCKED,
    CLOSED,
    UNKNOWN
}
