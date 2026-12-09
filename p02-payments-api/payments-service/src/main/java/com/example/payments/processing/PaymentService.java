package com.example.payments.processing;

import com.example.payments.api.ApiProblemException;
import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.api.Problem;
import com.example.payments.config.ProcessingProperties;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentRepository;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.idempotency.IdempotencyRecord;
import com.example.payments.idempotency.IdempotencyStore;
import com.example.payments.idempotency.RequestFingerprint;
import com.example.payments.validation.CutOffPolicy;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Takes a payment from RECEIVED to BOOKED (or REJECTED), exactly once per idempotency key.
 *
 * <pre>
 *   T1  claim the key + store the payment as RECEIVED          one transaction: both or neither
 *   T2  book it in the ledger + store the answer with the key  one transaction: both or neither
 * </pre>
 *
 * Who owns a key is decided by the database, not by Java: the primary key of idempotency_record lets
 * exactly one INSERT through, even for two requests in the same millisecond on two servers. A request
 * that loses reads the winner's record and answers from it: the stored answer (a replay), 409 while the
 * winner is still working, or 409 when the key was used for a different payment.
 *
 * <p>TransactionTemplate instead of {@code @Transactional}: one call needs two separate transactions,
 * and T2 must be retryable on its own.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    /** Attempts to claim a key whose holder vanished between our failed INSERT and our read (it rolled back). */
    private static final int CLAIM_ATTEMPTS = 3;

    private final PaymentRepository payments;
    private final IdempotencyStore idempotency;
    private final Booking booking;
    private final SubmissionResponses responses;
    private final CutOffPolicy cutOff;
    private final ProcessingProperties settings;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Counter bookingConflicts;
    private final Counter bookingGaveUp;

    public PaymentService(PaymentRepository payments, IdempotencyStore idempotency, Booking booking,
                          SubmissionResponses responses, CutOffPolicy cutOff, ProcessingProperties settings,
                          Clock clock, PlatformTransactionManager transactions, MeterRegistry meters) {
        this.payments = payments;
        this.idempotency = idempotency;
        this.booking = booking;
        this.responses = responses;
        this.cutOff = cutOff;
        this.settings = settings;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        this.bookingConflicts = Counter.builder("payments.booking.conflicts")
                .description("Booking attempts that lost an optimistic-locking race on an account")
                .register(meters);
        this.bookingGaveUp = Counter.builder("payments.booking.gave.up")
                .description("Payments left VALIDATED because their accounts stayed busy for every attempt")
                .register(meters);
    }

    /** POST /payments. Returns the answer to send, or throws an ApiProblemException for a 409. */
    public SubmissionResult submit(String clientId, String idempotencyKey, PaymentInstruction instruction) {
        String fingerprint = RequestFingerprint.of(instruction);
        for (int attempt = 1; ; attempt++) {
            UUID paymentId = UUID.randomUUID();
            try {
                receive(clientId, idempotencyKey, fingerprint, paymentId, instruction);
            } catch (DuplicateKeyException keyTaken) {
                Optional<IdempotencyRecord> existing = idempotency.find(clientId, idempotencyKey);
                if (existing.isPresent()) {
                    return answerFromExisting(existing.get(), fingerprint, clientId, idempotencyKey);
                }
                if (attempt == CLAIM_ATTEMPTS) {
                    throw keyTaken;
                }
                continue; // the holder rolled back: the key is free again
            }
            return process(clientId, idempotencyKey, paymentId);
        }
    }

    @Transactional(readOnly = true)
    public Optional<Payment> find(String clientId, UUID id) {
        return payments.findByIdAndClientId(id, clientId);
    }

    /** T1. The INSERT of the key runs first: it is the lock. If it fails, nothing else was written. */
    private void receive(String clientId, String key, String fingerprint, UUID paymentId,
                         PaymentInstruction instruction) {
        Instant now = clock.instant();
        LocalDate requested = instruction.requestedExecutionDate() != null
                ? instruction.requestedExecutionDate()
                : cutOff.today(now);
        LocalDate executionDate = cutOff.executionDate(requested, now);
        tx.executeWithoutResult(status -> {
            idempotency.claim(clientId, key, fingerprint, paymentId, now);
            payments.save(Payment.received(paymentId, clientId, instruction, requested, executionDate,
                    MDC.get(CorrelationIdFilter.MDC_KEY), now));
        });
        // Iban.toString() is masked, so this line never holds a full account number.
        log.info("payment {} received: {} from {} to {}, execution date {}", paymentId, instruction.amount(),
                instruction.debtor().iban(), instruction.creditor().iban(), executionDate);
    }

    private SubmissionResult answerFromExisting(IdempotencyRecord record, String fingerprint, String clientId,
                                                String key) {
        if (!record.requestHash().equals(fingerprint)) {
            throw new ApiProblemException(Problem.IDEMPOTENCY_KEY_REUSED,
                    "This Idempotency-Key was already used for a different payment. Use a new key for a new payment.");
        }
        if (record.completed()) {
            return new SubmissionResult(record.responseStatus(), record.paymentId(), record.responseBody(), true);
        }
        Instant now = clock.instant();
        if (record.claimedAt().isBefore(now.minus(settings.idempotencyLease()))
                && idempotency.takeOver(clientId, key, record.claimedAt(), now)) {
            // The request that claimed the key stopped between T1 and T2 (its process died). The payment is
            // stored as RECEIVED, so this request finishes that payment instead of creating another one.
            log.warn("payment {}: its request has been unfinished since {}; a retry resumes it",
                    record.paymentId(), record.claimedAt());
            return process(clientId, key, record.paymentId());
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "1");
        throw new ApiProblemException(Problem.REQUEST_IN_PROGRESS,
                "A request with this Idempotency-Key is still being processed. Retry in a second to get its result.",
                Map.of("paymentId", record.paymentId()), headers);
    }

    /** T2, retried when another payment changed one of the same accounts first (optimistic locking). */
    private SubmissionResult process(String clientId, String key, UUID paymentId) {
        int attempts = settings.bookingAttempts();
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                return tx.execute(status -> finish(clientId, key, paymentId, true));
            } catch (ConcurrencyFailureException conflict) {
                // The whole transaction rolled back: no balance, entry or stored answer was written.
                bookingConflicts.increment();
                log.debug("payment {}: booking attempt {} lost a race on an account, retrying", paymentId, attempt);
                if (attempt < attempts) {
                    pause(attempt);
                }
            }
        }
        // The accounts stayed busy for every attempt. The payment is not lost: it is answered 202 and stays
        // VALIDATED, and the catch-up job books it once the accounts are quiet.
        bookingGaveUp.increment();
        log.warn("payment {}: accounts still busy after {} attempts, left VALIDATED", paymentId, attempts);
        return tx.execute(status -> finish(clientId, key, paymentId, false));
    }

    /** One transaction: take the payment as far as it can go today, then store the answer with the key. */
    private SubmissionResult finish(String clientId, String key, UUID paymentId, boolean mayBook) {
        Instant now = clock.instant();
        Payment payment = payments.findById(paymentId)
                .orElseThrow(() -> new IllegalStateException("payment " + paymentId + " is missing"));
        if (payment.getStatus() == PaymentStatus.RECEIVED) {
            payment.markValidated(now);
        }
        if (mayBook && payment.getStatus() == PaymentStatus.VALIDATED) {
            if (isDue(payment, now)) {
                booking.book(payment, now);
            } else {
                log.info("payment {} validated, waits for its execution date {}", paymentId,
                        payment.getExecutionDate());
            }
        }
        // Send the UPDATEs now, so that a version conflict surfaces here, inside the retry loop.
        payments.flush();
        SubmissionResult result = responses.render(payment);
        if (!idempotency.complete(clientId, key, result.status(), result.body(), now)) {
            // Another request completed this key first (possible only after a takeover): its answer stands.
            IdempotencyRecord done = idempotency.find(clientId, key).orElseThrow();
            return new SubmissionResult(done.responseStatus(), done.paymentId(), done.responseBody(), true);
        }
        return result;
    }

    /** A payment is booked on its execution date, not before (future-dated, or received after the cut-off). */
    private boolean isDue(Payment payment, Instant now) {
        return !payment.getExecutionDate().isAfter(cutOff.today(now));
    }

    /**
     * "Full jitter" back-off: a random pause up to a cap that doubles per attempt (10, 20, 40 ... 320 ms).
     * Random, so two payments that just collided do not collide again in lockstep.
     */
    private static void pause(int attempt) {
        long cap = 5L << Math.min(attempt, 6);
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(cap));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to retry a booking", e);
        }
    }
}
