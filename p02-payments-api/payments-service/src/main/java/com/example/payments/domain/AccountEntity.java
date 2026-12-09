package com.example.payments.domain;

import com.example.ledger.model.Account;
import com.example.ledger.model.AccountId;
import com.example.ledger.model.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Currency;
import java.util.Objects;

/**
 * One row of the account table. The money rules (no overdraft, one currency per account) are not
 * repeated here: {@link #toLedgerAccount()} hands the numbers to the Project 1 {@link Account}, which
 * decides, and {@link #setBalance} stores the balance it computed.
 */
@Entity
@Table(name = "account")
public class AccountEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY) // the database numbers the rows
    private Long id;

    @Column(name = "account_number", nullable = false, updatable = false, length = 34)
    private String accountNumber;

    @Column(name = "owner_name", nullable = false, length = 140)
    private String ownerName;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(nullable = false, precision = 21, scale = 3)
    private BigDecimal balance;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, updatable = false, length = 16)
    private AccountKind kind;

    /**
     * Optimistic locking, the point of this class. Two payments that debit this account at the same time
     * both read version 7. The first "UPDATE ... WHERE id = ? AND version = 7" matches and writes 8; the
     * second matches no row, so Hibernate throws instead of overwriting the first debit (a "lost update",
     * which would create money). The payment service then retries the second payment with fresh data.
     */
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** For JPA only. */
    protected AccountEntity() {
    }

    public static AccountEntity open(String accountNumber, String ownerName, AccountKind kind, Money openingBalance,
                                     Instant now) {
        // Building the Project 1 Account first applies its checks: valid number, balance not negative.
        Account checked = Account.open(AccountId.of(accountNumber), openingBalance);
        AccountEntity a = new AccountEntity();
        a.accountNumber = checked.id().value();
        a.ownerName = Objects.requireNonNull(ownerName, "ownerName must not be null");
        a.kind = Objects.requireNonNull(kind, "kind must not be null");
        a.currency = checked.currency().getCurrencyCode();
        a.balance = checked.balance().amount();
        a.createdAt = now;
        a.updatedAt = now;
        return a;
    }

    /** This row as a Project 1 Account. The column has 3 decimals; the currency decides how many count. */
    public Account toLedgerAccount() {
        return new Account(AccountId.of(accountNumber), Money.currency(currency), balance());
    }

    /** Stores the balance a Project 1 Account computed. Hibernate sends the UPDATE at the next flush. */
    public void setBalance(Money newBalance, Instant now) {
        if (!newBalance.currency().getCurrencyCode().equals(currency)) {
            throw new IllegalArgumentException("account " + AccountId.of(accountNumber) + " holds " + currency
                    + ", not " + newBalance.currency());
        }
        balance = newBalance.amount();
        updatedAt = now;
    }

    /** "1000.000" in the column is EUR 1000.00; setScale with UNNECESSARY throws rather than round a digit away. */
    public Money balance() {
        Currency c = Money.currency(currency);
        return new Money(balance.setScale(c.getDefaultFractionDigits(), RoundingMode.UNNECESSARY), c);
    }

    public Long getId() {
        return id;
    }

    public String getAccountNumber() {
        return accountNumber;
    }

    public String getOwnerName() {
        return ownerName;
    }

    public String getCurrency() {
        return currency;
    }

    public AccountKind getKind() {
        return kind;
    }

    public Long getVersion() {
        return version;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
