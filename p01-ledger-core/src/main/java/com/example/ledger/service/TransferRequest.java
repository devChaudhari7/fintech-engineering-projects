package com.example.ledger.service;

import com.example.ledger.model.AccountId;
import com.example.ledger.model.Money;

import java.util.Objects;

/**
 * What the client asked for: from where, to where, how much. The idempotency store compares requests to
 * spot a key that is reused for a DIFFERENT transfer.
 */
public record TransferRequest(AccountId from, AccountId to, Money amount) {

    public TransferRequest {
        Objects.requireNonNull(from, "from must not be null");
        Objects.requireNonNull(to, "to must not be null");
        Objects.requireNonNull(amount, "amount must not be null");
    }
}
