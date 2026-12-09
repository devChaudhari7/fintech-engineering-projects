package com.example.ledger.exception;

/**
 * An idempotency key that already belongs to one transfer was sent with different details (another
 * amount or other accounts). That is a client bug; guessing which request was meant could move the
 * wrong money, so the ledger refuses.
 */
public final class IdempotencyKeyConflictException extends LedgerException {

    public IdempotencyKeyConflictException(String idempotencyKey) {
        super(ErrorCode.IDEMPOTENCY_KEY_CONFLICT,
                "idempotency key '" + idempotencyKey + "' was already used for a different transfer");
    }
}
