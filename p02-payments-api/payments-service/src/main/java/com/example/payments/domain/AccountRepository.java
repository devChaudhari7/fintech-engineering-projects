package com.example.payments.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** Spring Data writes the SQL from the method names. */
public interface AccountRepository extends JpaRepository<AccountEntity, Long> {

    Optional<AccountEntity> findByAccountNumber(String accountNumber);

    /** The clearing account of a currency. "First" keeps the query safe if someone ever adds a second one. */
    Optional<AccountEntity> findFirstByKindAndCurrencyOrderByIdAsc(AccountKind kind, String currency);
}
