package com.example.ledger.store;

import com.example.ledger.model.Account;
import com.example.ledger.model.AccountId;

import java.util.List;
import java.util.Optional;

/**
 * Where accounts live. TransferService depends on this interface, not on a concrete class (dependency
 * inversion), so a later project can plug in a PostgreSQL version without touching the transfer logic,
 * and tests use the fast in-memory one.
 */
public interface AccountRepository {

    Optional<Account> findById(AccountId id);

    /** Inserts the account, or replaces the stored version that has the same id. */
    void save(Account account);

    List<Account> findAll();
}
