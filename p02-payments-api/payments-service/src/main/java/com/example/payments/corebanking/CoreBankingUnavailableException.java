package com.example.payments.corebanking;

/**
 * Core banking gave no usable answer: timeout, connection refused, HTTP 5xx, unreadable body, or the
 * circuit breaker is open. "No answer" is not "no": the payment waits and is checked again later.
 */
public class CoreBankingUnavailableException extends RuntimeException {

    public CoreBankingUnavailableException(String message) {
        super(message);
    }

    public CoreBankingUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
