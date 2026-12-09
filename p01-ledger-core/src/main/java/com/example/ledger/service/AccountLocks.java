package com.example.ledger.service;

import com.example.ledger.model.AccountId;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * One lock per account, plus the single rule that prevents deadlock: code that needs several account locks
 * always takes them in ascending AccountId order.
 *
 * <p>Why that works: a deadlock needs a cycle. Thread 1 holds A and waits for B while thread 2 holds B and
 * waits for A. If every thread locks the lower id first, thread 2 must lock A before B, so it can never
 * hold B while waiting for A: no cycle, no deadlock. This breaks "circular wait", one of the four Coffman
 * conditions that must all hold for a deadlock to happen.
 *
 * <p>ReentrantLock instead of {@code synchronized}, because the number of locks varies (2 for a transfer,
 * 3 with a fee, every account for an audit) and nested synchronized blocks cannot express a variable
 * number. The locks are non-fair (the default): faster under contention, and the critical sections are
 * microseconds long, so no thread waits long enough for fairness to matter.
 */
public final class AccountLocks {

    private final ConcurrentMap<AccountId, ReentrantLock> locks = new ConcurrentHashMap<>();

    /** Locks every given account in ascending id order, runs the action, then unlocks, even if it throws. */
    public <T> T withLocks(Collection<AccountId> accountIds, Supplier<T> action) {
        // A TreeSet sorts by AccountId.compareTo and drops duplicates (one lock per account is enough).
        SortedSet<AccountId> ordered = new TreeSet<>(accountIds);
        Deque<ReentrantLock> held = new ArrayDeque<>(ordered.size());
        try {
            for (AccountId id : ordered) {
                // computeIfAbsent is atomic: two threads asking for a new account's lock get the same object.
                ReentrantLock lock = locks.computeIfAbsent(id, ignored -> new ReentrantLock());
                lock.lock();
                held.push(lock);
            }
            return action.get();
        } finally {
            // Release in reverse order of acquisition. Unlocking never blocks, so the order is not needed for
            // correctness, but "last locked, first unlocked" keeps nested locking easy to reason about.
            while (!held.isEmpty()) {
                held.pop().unlock();
            }
        }
    }
}
