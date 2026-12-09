package com.example.ledger.exception;

/**
 * Two amounts, or an amount and an account, are in different currencies. The ledger never converts
 * currencies implicitly: an FX conversion is a separate business operation with its own rate and entries.
 */
public final class CurrencyMismatchException extends LedgerException {

    public CurrencyMismatchException(String message) {
        super(ErrorCode.CURRENCY_MISMATCH, message);
    }
}
