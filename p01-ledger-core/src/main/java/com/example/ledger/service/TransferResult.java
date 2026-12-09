package com.example.ledger.service;

import com.example.ledger.model.AccountId;
import com.example.ledger.model.LedgerEntry;
import com.example.ledger.model.Money;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A posted transfer. A retry with the same idempotency key gets this exact object back.
 *
 * @param entries       the 2 ledger entries (debit, credit), or 4 when a fee was charged
 * @param correlationId correlation id of the call that actually moved the money, so support can find the
 *                      original log lines when they investigate a replayed request
 */
public record TransferResult(String transferId, String idempotencyKey, AccountId from, AccountId to,
                             Money amount, Money fee, List<LedgerEntry> entries, Instant postedAt,
                             String correlationId) {

    public TransferResult {
        Objects.requireNonNull(transferId, "transferId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(from, "from must not be null");
        Objects.requireNonNull(to, "to must not be null");
        Objects.requireNonNull(amount, "amount must not be null");
        Objects.requireNonNull(fee, "fee must not be null");
        Objects.requireNonNull(postedAt, "postedAt must not be null");
        Objects.requireNonNull(correlationId, "correlationId must not be null");
        entries = List.copyOf(entries); // immutable copy: a result can be shared between threads safely
    }
}
