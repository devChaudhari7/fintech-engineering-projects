package com.example.ledger.sim;

import com.example.ledger.sim.TransferSimulation.Config;
import com.example.ledger.sim.TransferSimulation.FeeMode;
import com.example.ledger.sim.TransferSimulation.Report;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Negative control for ConcurrencyTest. A check that can never fail proves nothing, so these tests build a
 * real deadlock on purpose (two threads, two locks, opposite order: exactly the bug that ordering by
 * account id prevents) and check what the watchdog makes of it.
 */
class DeadlockWatchdogTest {

    @Test
    @Timeout(30)
    void findsTwoThreadsThatTookTheSameTwoLocksInOppositeOrder() throws Exception {
        List<Thread> pair = startDeadlockedPair("negative-control-");
        try {
            assertThat(awaitDeadlock("negative-control-"))
                    .containsExactlyInAnyOrder("negative-control-1", "negative-control-2");
        } finally {
            stop(pair);
        }
        assertThat(DeadlockWatchdog.deadlockedThreads("negative-control-")).isEmpty();
    }

    @Test
    void reportsNothingWhenNoThreadIsDeadlocked() {
        assertThat(DeadlockWatchdog.deadlockedThreads("")).isEmpty();
    }

    @Test
    @Timeout(60)
    void aSimulationIgnoresDeadlockedThreadsThatAreNotItsOwn() throws Exception {
        // A deadlocked thread never ends, so leftovers of an earlier simulation in the same JVM stay deadlocked
        // for ever. They must not be blamed on a later simulation. Run numbers start at 1, so "sim-0-" can
        // only be such a leftover.
        List<Thread> leftovers = startDeadlockedPair("sim-0-worker-");
        try {
            awaitDeadlock("sim-0-worker-");

            Report report = new TransferSimulation(new Config(10, 4, 1_000, 7L, FeeMode.NONE)).run();

            assertThat(report.deadlockChecks()).as("the watchdog looked while the leftovers were deadlocked").isPositive();
            assertThat(report.invariantHeld()).isTrue();
        } finally {
            stop(leftovers);
        }
    }

    /** Starts two threads, named prefix1 and prefix2, that lock the same two locks in opposite order. */
    private static List<Thread> startDeadlockedPair(String namePrefix) {
        ReentrantLock lockA = new ReentrantLock();
        ReentrantLock lockB = new ReentrantLock();
        CountDownLatch bothHoldTheirFirstLock = new CountDownLatch(2);
        return List.of(
                Thread.ofPlatform().name(namePrefix + 1).daemon().start(() -> lockNaively(lockA, lockB, bothHoldTheirFirstLock)),
                Thread.ofPlatform().name(namePrefix + 2).daemon().start(() -> lockNaively(lockB, lockA, bothHoldTheirFirstLock)));
    }

    private static List<String> awaitDeadlock(String namePrefix) throws InterruptedException {
        List<String> deadlocked = List.of();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (deadlocked.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
            deadlocked = DeadlockWatchdog.deadlockedThreads(namePrefix);
        }
        assertThat(deadlocked).as("the two threads deadlocked").hasSize(2);
        return deadlocked;
    }

    /** lockInterruptibly lets an interrupt break the deadlock, so the threads do not linger in the test JVM. */
    private static void stop(List<Thread> threads) throws InterruptedException {
        threads.forEach(Thread::interrupt);
        for (Thread thread : threads) {
            thread.join();
        }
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
