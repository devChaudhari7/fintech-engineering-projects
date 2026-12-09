package com.example.ledger.exception;

import com.example.ledger.model.AccountId;
import com.example.ledger.model.Money;

/**
 * The account cannot pay. Carries the numbers as fields, so code can react to them without parsing the
 * message. The message prints the account masked (AccountId.toString), so it is safe to log.
 */
public final class InsufficientFundsException extends LedgerException {

    private final AccountId accountId;
    private final Money available;
    private final Money required;

    public InsufficientFundsException(AccountId accountId, Money available, Money required) {
        super(ErrorCode.INSUFFICIENT_FUNDS,
                "account %s has %s but needs %s".formatted(accountId, available, required));
        this.accountId = accountId;
        this.available = available;
        this.required = required;
    }

    public AccountId accountId() {
        return accountId;
    }

    public Money available() {
        return available;
    }

    /** What the debit needed: for a transfer with a fee, the amount plus the fee. */
    public Money required() {
        return required;
    }
}
