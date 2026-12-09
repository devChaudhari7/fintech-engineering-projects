package com.example.ledger.exception;

import com.example.ledger.model.AccountId;

/** No account with this id exists. The message shows the id masked. */
public final class AccountNotFoundException extends LedgerException {

    private final AccountId accountId;

    public AccountNotFoundException(AccountId accountId) {
        super(ErrorCode.ACCOUNT_NOT_FOUND, "account " + accountId + " does not exist");
        this.accountId = accountId;
    }

    public AccountId accountId() {
        return accountId;
    }
}
