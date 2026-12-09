package com.example.payments.domain;

import com.example.ledger.model.Money;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The entity mapping against the real migrated schema (H2): Hibernate's "validate" passed if we got here. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("h2")
class PaymentRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-12-09T09:00:00Z");

    @Autowired
    PaymentRepository payments;

    @Autowired
    TestEntityManager entityManager;

    @Test
    void storesAndReadsBackAPaymentForItsOwnerOnly() {
        UUID id = UUID.randomUUID();
        LocalDate today = LocalDate.of(2026, 12, 9);
        payments.saveAndFlush(Payment.received(id, "client-a", PaymentTest.instruction("125.5", "EUR"), today, today, "cid", NOW));
        entityManager.clear(); // forget the object, so the next read really comes from the database

        Payment read = payments.findByIdAndClientId(id, "client-a").orElseThrow();
        assertThat(read.money()).isEqualTo(Money.of("125.50", "EUR")); // NUMERIC(21,3) reads "125.500"
        assertThat(read.getVersion()).isZero();
        assertThat(payments.findByIdAndClientId(id, "client-b")).isEmpty();
    }

    @Test
    void everyUpdateIncrementsTheVersion() {
        UUID id = UUID.randomUUID();
        LocalDate today = LocalDate.of(2026, 12, 9);
        Payment p = payments.saveAndFlush(Payment.received(id, "client-a", PaymentTest.instruction("10", "JPY"), today, today, null, NOW));
        p.markValidated(NOW.plusSeconds(1));
        payments.saveAndFlush(p);
        assertThat(p.getVersion()).isEqualTo(1L);
        assertThat(p.money()).isEqualTo(Money.of("10", "JPY"));
    }
}
