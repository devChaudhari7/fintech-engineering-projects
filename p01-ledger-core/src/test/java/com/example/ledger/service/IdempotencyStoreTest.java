package com.example.ledger.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import static com.example.ledger.service.TestLedger.ALICE;
import static com.example.ledger.service.TestLedger.BOB;
import static com.example.ledger.service.TestLedger.eur;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hardest path of the idempotency store, made deterministic with latches instead of luck: a duplicate
 * arrives while the first attempt is still running, and the first attempt then fails. The duplicate must
 * receive that same failure (not wait for ever, and not run a second transfer), and the key must be free
 * again afterwards, because nothing moved.
 */
class IdempotencyStoreTest {

    private static final TransferRequest REQUEST = new TransferRequest(ALICE, BOB, eur("1.00"));

    private final IdempotencyStore store = new IdempotencyStore();

    @Test
    @Timeout(10)
    void aDuplicateWaitingForAFirstAttemptThatThrowsAnExceptionReceivesThatException() throws Exception {
        assertWaitingDuplicateReceives(new IllegalStateException("simulated failure of the first attempt"));
    }

    @Test
    @Timeout(10)
    void aDuplicateWaitingForAFirstAttemptThatThrowsAnErrorReceivesThatError() throws Exception {
        assertWaitingDuplicateReceives(new StackOverflowError("simulated"));
    }

    private void assertWaitingDuplicateReceives(Throwable failure) throws Exception {
        // Duplicates are recognised by equal requests (records compare field by field).
        assertThat(new TransferRequest(ALICE, BOB, eur("1.00"))).isEqualTo(REQUEST);
        CountDownLatch firstAttemptRunning = new CountDownLatch(1);
        CountDownLatch failNow = new CountDownLatch(1);
        Supplier<TransferResult> failingTransfer = () -> {
            firstAttemptRunning.countDown();
            awaitQuietly(failNow);
            if (failure instanceof RuntimeException exception) {
                throw exception;
            }
            throw (Error) failure;
        };
        Supplier<TransferResult> mustNotRun = () -> {
            throw new AssertionError("a duplicate must never run a transfer of its own");
        };
        AtomicReference<Throwable> firstGot = new AtomicReference<>();
        AtomicReference<Throwable> duplicateGot = new AtomicReference<>();

        Thread first = Thread.ofPlatform().start(() -> firstGot.set(callAndCatch(failingTransfer)));
        firstAttemptRunning.await(); // the first attempt owns the key and is in the middle of its transfer
        Thread duplicate = Thread.ofPlatform().start(() -> duplicateGot.set(callAndCatch(mustNotRun)));
        awaitParked(duplicate);      // the duplicate is now waiting for the first attempt's result
        failNow.countDown();         // ...and only now does the first attempt fail
        first.join();
        duplicate.join();

        assertThat(firstGot.get()).isSameAs(failure);
        assertThat(duplicateGot.get())
                .as("the duplicate gets the original failure, not a CompletionException wrapper")
                .isSameAs(failure);

        // The failed attempt freed the key, so a retry runs afresh instead of replaying the failure.
        TransferResult result = new TransferResult("T00000001", "k-1", ALICE, BOB, eur("1.00"), eur("0.00"),
                List.of(), Instant.EPOCH, "corr-1");
        IdempotencyStore.Outcome retry = store.executeOnce("k-1", REQUEST, () -> result);
        assertThat(retry.replayed()).isFalse();
        assertThat(retry.result()).isSameAs(result);
    }

    private Throwable callAndCatch(Supplier<TransferResult> transfer) {
        try {
            store.executeOnce("k-1", REQUEST, transfer);
            return null;
        } catch (RuntimeException | Error e) {
            return e;
        }
    }

    /**
     * Waits until the thread is parked: state WAITING with a blocker object, which is how
     * CompletableFuture.join() waits. A plain sleep would only make the race unlikely; this makes it impossible.
     */
    private static void awaitParked(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.WAITING || LockSupport.getBlocker(thread) == null) {
            if (thread.getState() == Thread.State.TERMINATED || System.nanoTime() > deadline) {
                throw new AssertionError("the duplicate never started waiting for the first attempt");
            }
            Thread.onSpinWait();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting", e);
        }
    }
}
