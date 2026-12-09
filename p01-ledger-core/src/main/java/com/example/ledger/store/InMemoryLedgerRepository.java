package com.example.ledger.store;

import com.example.ledger.model.AccountId;
import com.example.ledger.model.LedgerEntry;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Lock-free, thread-safe, append-only list of entries.
 *
 * <p>Limitation worth knowing: the entries of one transfer are added one at a time, so a reader looking at
 * the exact moment of posting could see two of a transfer's four entries. A database transaction hides
 * them until commit; in this project entries are only read after the posting threads have finished.
 */
public final class InMemoryLedgerRepository implements LedgerRepository {

    private final Queue<LedgerEntry> entries = new ConcurrentLinkedQueue<>();

    @Override
    public void append(List<LedgerEntry> newEntries) {
        entries.addAll(List.copyOf(newEntries));
    }

    @Override
    public List<LedgerEntry> findByAccount(AccountId accountId) {
        return entries.stream().filter(entry -> entry.accountId().equals(accountId)).toList();
    }

    @Override
    public List<LedgerEntry> findAll() {
        return List.copyOf(entries);
    }
}
