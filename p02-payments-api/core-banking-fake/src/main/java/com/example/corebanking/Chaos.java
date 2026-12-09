package com.example.corebanking;

import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the current {@link ChaosSettings} and applies them to a call.
 *
 * <p>The settings sit in an {@link AtomicReference}: request threads read them while an admin call may
 * replace them, and a reference swap is atomic, so a request sees either the old settings or the new
 * ones, never a mix of both.
 */
@Component
public class Chaos {

    private final AtomicReference<ChaosSettings> settings;

    public Chaos(FakeProperties properties) {
        this.settings = new AtomicReference<>(properties.chaos());
    }

    public ChaosSettings current() {
        return settings.get();
    }

    public ChaosSettings replace(ChaosSettings next) {
        settings.set(next);
        return next;
    }

    /**
     * Waits as configured, then decides whether this call fails.
     *
     * <p>Sleeping is cheap here because the fake runs on virtual threads (see application.yml): ten
     * thousand sleeping calls cost a little memory, not ten thousand operating-system threads. That keeps
     * the fake from becoming a second bottleneck in the experiment; the only thing that should run out
     * of threads is the payments service.
     *
     * @return true if the caller must answer with a failure
     */
    public boolean delayThenDecideFailure() throws InterruptedException {
        ChaosSettings now = settings.get();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long wait = now.delayMs() + (now.jitterMs() > 0 ? random.nextInt(now.jitterMs() + 1) : 0);
        if (wait > 0) {
            Thread.sleep(wait);
        }
        return random.nextDouble() < now.failureRate();
    }
}
