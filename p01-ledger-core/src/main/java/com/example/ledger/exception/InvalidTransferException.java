package com.example.ledger.exception;

/**
 * The request itself is unusable: missing fields, a zero or negative amount, the same account on both
 * sides, or a malformed idempotency key. A REST layer would answer 400 Bad Request.
 */
public final class InvalidTransferException extends LedgerException {

    public InvalidTransferException(String message) {
        super(ErrorCode.INVALID_TRANSFER, message);
    }
}
