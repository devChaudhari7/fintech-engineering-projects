package com.example.ledger.service;

import com.example.ledger.fee.FeeCalculator;
import com.example.ledger.model.Account;
import com.example.ledger.model.AccountId;
import com.example.ledger.model.Money;
import com.example.ledger.store.InMemoryAccountRepository;
import com.example.ledger.store.InMemoryLedgerRepository;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * Test fixture: a small ledger in a known state, with a fixed clock and a fee account. Real in-memory
 * implementations instead of mocks: they are fast, and they behave like the real thing.
 */
final class TestLedger {

    static final Instant NOW = Instant.parse("2026-12-09T10:15:30Z");
    static final AccountId ALICE = AccountId.of("100000000001");
    static final AccountId BOB = AccountId.of("100000000002");
    static final AccountId FEES = AccountId.of("900000000000");

    final InMemoryAccountRepository accounts = new InMemoryAccountRepository();
    final InMemoryLedgerRepository ledger = new InMemoryLedgerRepository();
    final AccountLocks locks = new AccountLocks();
    final TransferService service;

    TestLedger(FeeCalculator fees) {
        accounts.save(Account.open(FEES, eur("0.00")));
        service = new TransferService(accounts, ledger, locks, fees, FEES, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** Opens the account, or replaces it with this balance if it already exists. */
    TestLedger with(AccountId id, Money balance) {
        accounts.save(Account.open(id, balance));
        return this;
    }

    Money balance(AccountId id) {
        return accounts.findById(id).orElseThrow().balance();
    }

    static Money eur(String amount) {
        return Money.of(amount, "EUR");
    }
}
