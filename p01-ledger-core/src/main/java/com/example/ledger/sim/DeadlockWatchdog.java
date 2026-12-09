package com.example.ledger.sim;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Asks the JVM which threads are deadlocked: the same check {@code jstack} runs before it prints
 * "Found one Java-level deadlock". It covers both {@code synchronized} monitors and
 * {@code java.util.concurrent} locks such as ReentrantLock.
 */
public final class DeadlockWatchdog {

    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    private DeadlockWatchdog() {
    }

    /** Names of the deadlocked threads whose name starts with the prefix. An empty list means no deadlock. */
    public static List<String> deadlockedThreads(String namePrefix) {
        Objects.requireNonNull(namePrefix, "namePrefix must not be null");
        long[] ids = THREADS.findDeadlockedThreads();
        if (ids == null) {
            return List.of();
        }
        return Arrays.stream(THREADS.getThreadInfo(ids))
                .filter(Objects::nonNull) // a thread can end between the two calls
                .map(ThreadInfo::getThreadName)
                .filter(name -> name.startsWith(namePrefix))
                .toList();
    }
}
