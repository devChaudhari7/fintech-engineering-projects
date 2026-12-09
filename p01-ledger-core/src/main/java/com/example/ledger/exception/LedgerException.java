package com.example.ledger.exception;

import java.util.Objects;

/**
 * Base class for every rule the ledger refuses to break.
 *
 * <p>Unchecked (extends RuntimeException), like the exceptions in Spring: a caller catches the specific
 * subtype it can do something about, and everything else travels up to one error handler. The message
 * starts with the code ("INSUFFICIENT_FUNDS: ...") so a plain-text log search finds it too.
 */
public class LedgerException extends RuntimeException {

    private final ErrorCode code;

    public LedgerException(ErrorCode code, String message) {
        super(Objects.requireNonNull(code, "code must not be null") + ": " + message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
