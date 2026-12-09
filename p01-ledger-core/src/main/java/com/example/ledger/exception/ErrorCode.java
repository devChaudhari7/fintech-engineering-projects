package com.example.ledger.exception;

/**
 * Stable, searchable codes for every business rejection.
 *
 * <p>Support teams search logs and build alerts on codes, and a REST layer maps them to HTTP responses.
 * The human-readable message next to the code is free to change; the code is not.
 */
public enum ErrorCode {
    INVALID_TRANSFER,
    ACCOUNT_NOT_FOUND,
    CURRENCY_MISMATCH,
    INSUFFICIENT_FUNDS,
    IDEMPOTENCY_KEY_CONFLICT
}
