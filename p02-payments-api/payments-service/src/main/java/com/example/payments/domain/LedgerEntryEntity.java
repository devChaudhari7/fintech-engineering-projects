package com.example.payments.domain;

import com.example.ledger.model.LedgerEntry;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * One row of the ledger. {@code @Immutable}: Hibernate never sends an UPDATE for it. The ledger is
 * append-only; a mistake is corrected with a new, opposite entry, never by editing an old one.
 */
@Entity
@Immutable
@Table(name = "ledger_entry")
public class LedgerEntryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "entry_ref", nullable = false, length = 64)
    private String entryRef;

    @Column(name = "account_id", nullable = false)
    private Long accountId;

    @Column(nullable = false, precision = 21, scale = 3)
    private BigDecimal amount;

    @Column(nullable = false, length = 3)
    private String currency;

    @Column(nullable = false, length = 64)
    private String reference;

    @Column(name = "posted_at", nullable = false)
    private Instant postedAt;

    /** For JPA only. */
    protected LedgerEntryEntity() {
    }

    /** A Project 1 LedgerEntry (already checked: not zero, has a reference) as a row of this account. */
    public static LedgerEntryEntity of(LedgerEntry entry, AccountEntity account) {
        if (!entry.accountId().value().equals(account.getAccountNumber())) {
            throw new IllegalArgumentException("entry " + entry.id() + " is for account " + entry.accountId()
                    + ", not for this one");
        }
        LedgerEntryEntity e = new LedgerEntryEntity();
        e.entryRef = entry.id();
        e.accountId = account.getId();
        e.amount = entry.amount().amount();
        e.currency = entry.amount().currency().getCurrencyCode();
        e.reference = entry.reference();
        e.postedAt = entry.timestamp();
        return e;
    }

    public String getEntryRef() {
        return entryRef;
    }

    public Long getAccountId() {
        return accountId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getReference() {
        return reference;
    }

    public Instant getPostedAt() {
        return postedAt;
    }
}
