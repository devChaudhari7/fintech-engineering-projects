package com.example.ledger.service;

import com.example.ledger.exception.IdempotencyKeyConflictException;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * Remembers which idempotency keys have already moved money.
 *
 * <p>A client whose request timed out cannot know whether the transfer happened, so it retries with the
 * same key. This store makes the retry return the first result instead of moving the money twice, even
 * when the retry arrives while the first attempt is still running on another thread.
 *
 * <p>Rules: a key that moved money keeps its result (a production system would expire keys after a day or
 * so); the same key with different details is refused; a failed attempt moved no money, so it does not
 * use up the key and the client may retry with it.
 */
final class IdempotencyStore {

    /** The result, and whether it was replayed from an earlier call or produced by this one. */
    record Outcome(TransferResult result, boolean replayed) {
    }

    /** One key: what was asked for, and the result (which may still be in progress on another thread). */
    private record Entry(TransferRequest request, CompletableFuture<TransferResult> result) {
    }

    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();

    Outcome executeOnce(String key, TransferRequest request, Supplier<TransferResult> transfer) {
        Entry mine = new Entry(request, new CompletableFuture<>());
        // putIfAbsent is atomic: exactly one thread wins a new key; every other thread gets the winner's entry.
        Entry existing = entries.putIfAbsent(key, mine);
        if (existing != null) {
            if (!existing.request().equals(request)) {
                throw new IdempotencyKeyConflictException(key);
            }
            // A duplicate: wait for the first attempt (it may still be running) and hand back its result.
            return new Outcome(await(existing.result()), true);
        }
        try {
            TransferResult result = transfer.get();
            mine.result().complete(result);
            return new Outcome(result, false);
        } catch (RuntimeException | Error e) {
            // Nothing moved, so free the key FIRST (a retry starts afresh), then wake any waiting duplicates
            // with the same failure, so none of them waits for ever.
            entries.remove(key, mine);
            mine.result().completeExceptionally(e);
            throw e;
        }
    }

    private static TransferResult await(CompletableFuture<TransferResult> result) {
        try {
            return result.join();
        } catch (CompletionException e) {
            // join() wraps the first attempt's failure; rethrow the original so callers see the real type.
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            if (e.getCause() instanceof Error cause) {
                throw cause;
            }
            throw e;
        }
    }
}
