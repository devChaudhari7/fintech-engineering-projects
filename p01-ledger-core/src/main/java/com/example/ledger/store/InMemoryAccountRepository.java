package com.example.ledger.store;

import com.example.ledger.model.Account;
import com.example.ledger.model.AccountId;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe in-memory store.
 *
 * <p>ConcurrentHashMap lets many threads read and write different accounts at once without corrupting the
 * map. It does NOT make a read-check-write sequence ("read the balance, check it, save the new balance")
 * atomic; that is the job of the account locks in TransferService.
 */
public final class InMemoryAccountRepository implements AccountRepository {

    private final ConcurrentMap<AccountId, Account> accounts = new ConcurrentHashMap<>();

    @Override
    public Optional<Account> findById(AccountId id) {
        return Optional.ofNullable(accounts.get(id));
    }

    @Override
    public void save(Account account) {
        Objects.requireNonNull(account, "account must not be null");
        accounts.put(account.id(), account);
    }

    @Override
    public List<Account> findAll() {
        return List.copyOf(accounts.values());
    }
}
