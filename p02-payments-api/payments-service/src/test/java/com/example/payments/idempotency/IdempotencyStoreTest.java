package com.example.payments.idempotency;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The SQL of the idempotency table on H2. Each test runs in a transaction that is rolled back. */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("h2")
@Import(IdempotencyStore.class)
class IdempotencyStoreTest {

    static final Instant T0 = Instant.parse("2026-12-09T09:00:00Z");

    @Autowired
    IdempotencyStore store;

    @Test
    void aClientCanClaimAKeyOnlyOnceButAnotherClientMayUseItToo() {
        store.claim("client-a", "key-0000001", "hash-1", UUID.randomUUID(), T0);

        assertThatThrownBy(() -> store.claim("client-a", "key-0000001", "hash-2", UUID.randomUUID(), T0))
                .isInstanceOf(DuplicateKeyException.class);
        store.claim("client-b", "key-0000001", "hash-1", UUID.randomUUID(), T0);
    }

    @Test
    void theAnswerIsStoredOnce() {
        UUID payment = UUID.randomUUID();
        store.claim("client-a", "key-0000002", "hash-1", payment, T0);
        assertThat(store.find("client-a", "key-0000002")).hasValue(
                new IdempotencyRecord("hash-1", false, payment, null, null, T0));

        assertThat(store.complete("client-a", "key-0000002", 201, "{\"status\":\"BOOKED\"}", T0.plusSeconds(1))).isTrue();
        assertThat(store.complete("client-a", "key-0000002", 500, "{}", T0.plusSeconds(2))).isFalse();
        assertThat(store.find("client-a", "key-0000002")).hasValue(
                new IdempotencyRecord("hash-1", true, payment, 201, "{\"status\":\"BOOKED\"}", T0));
    }

    @Test
    void ofTwoTakeOversOfTheSameClaimOnlyTheFirstWins() {
        store.claim("client-a", "key-0000003", "hash-1", UUID.randomUUID(), T0);
        Instant later = T0.plusSeconds(31);

        assertThat(store.takeOver("client-a", "key-0000003", T0, later)).isTrue();
        // The second one still believes the claim time is T0: its compare-and-set matches nothing.
        assertThat(store.takeOver("client-a", "key-0000003", T0, later.plusSeconds(1))).isFalse();
        assertThat(store.find("client-a", "key-0000003")).get().extracting(IdempotencyRecord::claimedAt).isEqualTo(later);
    }

    @Test
    void aCompletedKeyCannotBeTakenOver() {
        store.claim("client-a", "key-0000004", "hash-1", UUID.randomUUID(), T0);
        store.complete("client-a", "key-0000004", 201, "{}", T0);

        assertThat(store.takeOver("client-a", "key-0000004", T0, T0.plusSeconds(60))).isFalse();
    }

    @Test
    void anUnknownKeyHasNoRecord() {
        assertThat(store.find("client-a", "never-used-1")).isEmpty();
    }
}
