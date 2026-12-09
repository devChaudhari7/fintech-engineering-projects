package com.example.ledger.store;

import com.example.ledger.model.AccountId;
import com.example.ledger.model.LedgerEntry;

import java.util.List;

/** Append-only store of ledger entries. There is deliberately no update and no delete. */
public interface LedgerRepository {

    void append(List<LedgerEntry> entries);

    List<LedgerEntry> findByAccount(AccountId accountId);

    List<LedgerEntry> findAll();
}
