package com.example.payments.processing;

import com.example.payments.config.ProcessingProperties;
import com.example.payments.domain.PaymentRepository;
import com.example.payments.validation.CutOffPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Finishes what the request could not: payments left RECEIVED while core banking was unavailable, and
 * payments VALIDATED that waited for their execution date or for busy accounts. Scheduled every 2 s
 * (2 s after the previous run ends) when payments.scheduling.enabled is true; tests call {@link #run()}.
 */
@Component
public class CatchUpJob {

    private static final Logger log = LoggerFactory.getLogger(CatchUpJob.class);

    /** Per run: a large backlog drains over several runs (about 100 every few seconds) instead of one long run. */
    static final int BATCH = 100;

    private final PaymentRepository payments;
    private final PaymentService service;
    private final CutOffPolicy cutOff;
    private final ProcessingProperties settings;
    private final Clock clock;

    public CatchUpJob(PaymentRepository payments, PaymentService service, CutOffPolicy cutOff,
                      ProcessingProperties settings, Clock clock) {
        this.payments = payments;
        this.service = service;
        this.cutOff = cutOff;
        this.settings = settings;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${payments.scheduling.catch-up-every:2s}")
    public void scheduledRun() {
        run();
    }

    /** Returns how many waiting payments it looked at. */
    public int run() {
        Instant now = clock.instant();
        // Untouched for longer than the idempotency lease: no request is still working on these.
        List<UUID> waiting = payments.findWaiting(cutOff.today(now), now.minus(settings.idempotencyLease()),
                PageRequest.of(0, BATCH));
        for (UUID id : waiting) {
            try {
                service.advance(id);
            } catch (RuntimeException e) {
                // One bad payment must not stop the others; it is picked up again next run.
                log.error("catch-up could not advance payment {}", id, e);
            }
        }
        if (!waiting.isEmpty()) {
            log.info("catch-up: looked at {} waiting payment(s)", waiting.size());
        }
        return waiting.size();
    }
}
