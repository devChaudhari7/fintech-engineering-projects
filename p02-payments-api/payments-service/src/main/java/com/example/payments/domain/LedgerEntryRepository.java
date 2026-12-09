package com.example.payments.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntryEntity, Long> {

    /** The entries of one payment (its id is the reference), debit "-1" first, credit "-2" second. */
    List<LedgerEntryEntity> findByReferenceOrderByEntryRefAsc(String reference);
}
