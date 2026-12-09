package com.example.corebanking;

/**
 * How badly the fake behaves right now.
 *
 * @param delayMs     fixed wait before every answer, in milliseconds (the "slow dependency")
 * @param jitterMs    extra random wait between 0 and this value, so latencies are not all identical
 * @param failureRate share of calls answered with 503 after the wait, from 0.0 (never) to 1.0 (always)
 */
public record ChaosSettings(int delayMs, int jitterMs, double failureRate) {

    /** Upper bound for both waits: 2 minutes is longer than any timeout worth testing. */
    static final int MAX_WAIT_MS = 120_000;

    public ChaosSettings {
        if (delayMs < 0 || delayMs > MAX_WAIT_MS) {
            throw new IllegalArgumentException("delayMs must be between 0 and " + MAX_WAIT_MS + ", got " + delayMs);
        }
        if (jitterMs < 0 || jitterMs > MAX_WAIT_MS) {
            throw new IllegalArgumentException("jitterMs must be between 0 and " + MAX_WAIT_MS + ", got " + jitterMs);
        }
        // "!(x >= 0 && x <= 1)" instead of "x < 0 || x > 1" also rejects NaN, which fails every comparison.
        if (!(failureRate >= 0.0 && failureRate <= 1.0)) {
            throw new IllegalArgumentException("failureRate must be between 0.0 and 1.0, got " + failureRate);
        }
    }
}
