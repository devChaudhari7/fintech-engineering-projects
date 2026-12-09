package com.example.ledger.service;

import com.example.ledger.model.AccountId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class AccountLocksTest {

    private static final AccountId A = AccountId.of("100000000001");
    private static final AccountId B = AccountId.of("100000000002");

    private final AccountLocks locks = new AccountLocks();

    @Test
    @Timeout(30)
    void oppositeOrderRequestsNeverDeadlockAndStillExcludeEachOther() throws Exception {
        // The exact pattern that deadlocks naive code (see DeadlockWatchdogTest): one thread keeps asking for
        // (A, B) while the other keeps asking for (B, A). withLocks sorts both into (A, B).
        int iterations = 100_000;
        int[] counter = {0}; // deliberately NOT thread-safe: only mutual exclusion keeps it correct
        CountDownLatch start = new CountDownLatch(1);
        Thread first = Thread.ofPlatform().daemon().start(() -> increment(start, iterations, List.of(A, B), counter));
        Thread second = Thread.ofPlatform().daemon().start(() -> increment(start, iterations, List.of(B, A), counter));

        start.countDown();
        first.join();
        second.join();

        assertThat(counter[0]).isEqualTo(2 * iterations); // no deadlock, and no lost update
    }

    @Test
    void locksAreReleasedEvenWhenTheActionThrows() throws Exception {
        assertThatIllegalStateException().isThrownBy(() -> locks.withLocks(List.of(A, B), () -> {
            throw new IllegalStateException("boom");
        }));

        // Another thread can take the same locks straight away.
        CompletableFuture<String> other = CompletableFuture.supplyAsync(() -> locks.withLocks(List.of(B, A), () -> "acquired"));
        assertThat(other.get(5, TimeUnit.SECONDS)).isEqualTo("acquired");
    }

    @Test
    void theSameAccountListedTwiceIsLockedOnce() {
        assertThat(locks.withLocks(List.of(A, A, B), () -> "ok")).isEqualTo("ok");
    }

    private void increment(CountDownLatch start, int iterations, List<AccountId> accounts, int[] counter) {
        try {
            start.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        for (int i = 0; i < iterations; i++) {
            locks.withLocks(accounts, () -> counter[0]++);
        }
    }
}
