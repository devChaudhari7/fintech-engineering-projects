package com.example.ledger.service;

import com.example.ledger.model.Account;
import com.example.ledger.model.AccountId;
import com.example.ledger.model.Money;
import com.example.ledger.store.AccountRepository;

import java.util.Currency;
import java.util.List;
import java.util.Objects;

/**
 * Read-only checks of the kind a reconciliation or support team runs.
 *
 * <p>{@link #totalBalance} takes a CONSISTENT snapshot: it locks every account, in the same ascending order
 * that transfers use (so it cannot deadlock with them), and only then adds the balances up. Without the
 * locks it could read account A just after a transfer debited it and account B just before the matching
 * credit, and report money that seems to have vanished for a microsecond.
 */
public final class LedgerAuditor {

    private final AccountRepository accounts;
    private final AccountLocks locks;

    public LedgerAuditor(AccountRepository accounts, AccountLocks locks) {
        this.accounts = Objects.requireNonNull(accounts, "accounts must not be null");
        this.locks = Objects.requireNonNull(locks, "locks must not be null");
    }

    /** Sum of every balance in the given currency, as of one instant. */
    public Money totalBalance(Currency currency) {
        Objects.requireNonNull(currency, "currency must not be null");
        List<AccountId> ids = accounts.findAll().stream().map(Account::id).toList();
        return locks.withLocks(ids, () -> ids.stream()
                .map(id -> accounts.findById(id).orElseThrow())
                .filter(account -> account.currency().equals(currency))
                .map(Account::balance)
                .reduce(Money.zero(currency), Money::plus));
    }
}
