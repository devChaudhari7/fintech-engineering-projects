package com.example.ledger.sim;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Negative control for ConcurrencyTest. A check that can never fail proves nothing, so this test builds a
 * real deadlock on purpose (two threads, two locks, opposite order, exactly the bug that ordering by
 * account id prevents) and proves the watchdog finds it.
 */
class DeadlockWatchdogTest {

    @Test
    @Timeout(30)
    void findsTwoThreadsThatTookTheSameTwoLocksInOppositeOrder() throws Exception {
        ReentrantLock lockA = new ReentrantLock();
        ReentrantLock lockB = new ReentrantLock();
        CountDownLatch bothHoldTheirFirstLock = new CountDownLatch(2);
        Thread first = Thread.ofPlatform().name("negative-control-1").daemon()
                .start(() -> lockNaively(lockA, lockB, bothHoldTheirFirstLock));
        Thread second = Thread.ofPlatform().name("negative-control-2").daemon()
                .start(() -> lockNaively(lockB, lockA, bothHoldTheirFirstLock));
        try {
            List<String> deadlocked = List.of();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (deadlocked.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(20);
                deadlocked = DeadlockWatchdog.deadlockedThreads("negative-control-");
            }

            assertThat(deadlocked).containsExactlyInAnyOrder("negative-control-1", "negative-control-2");
        } finally {
            // lockInterruptibly lets us break the deadlock, so the two threads do not linger in the test JVM.
            first.interrupt();
            second.interrupt();
            first.join();
            second.join();
        }
        assertThat(DeadlockWatchdog.deadlockedThreads("negative-control-")).isEmpty();
    }

    @Test
    void reportsNothingWhenNoThreadIsDeadlocked() {
        assertThat(DeadlockWatchdog.deadlockedThreads("")).isEmpty();
    }

    private static void lockNaively(ReentrantLock firstLock, ReentrantLock secondLock, CountDownLatch bothHoldTheirFirstLock) {
        try {
            firstLock.lockInterruptibly();
            try {
                bothHoldTheirFirstLock.countDown();
                bothHoldTheirFirstLock.await();   // make sure the other thread holds its first lock as well
                secondLock.lockInterruptibly();   // ...so now each thread waits for the other: deadlock
                secondLock.unlock();
            } finally {
                firstLock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();   // expected: the test interrupts us to clean up
        }
    }
}
