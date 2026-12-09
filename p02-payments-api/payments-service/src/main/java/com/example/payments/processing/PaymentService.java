package com.example.payments.processing;

import com.example.payments.api.ApiProblemException;
import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.api.Problem;
import com.example.payments.config.ProcessingProperties;
import com.example.payments.corebanking.AccountStatus;
import com.example.payments.corebanking.CoreBankingClient;
import com.example.payments.corebanking.CoreBankingUnavailableException;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentRepository;
import com.example.payments.domain.PaymentStatus;
import com.example.payments.events.OutboxWriter;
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
import java.util.function.Supplier;

/**
 * Takes a payment from RECEIVED to BOOKED (or REJECTED), exactly once per idempotency key.
 *
 * <pre>
 *   T1  claim the key + store the payment as RECEIVED          one transaction: all or nothing
 *       + its PaymentCreated event in the outbox
 *       ask core banking about the debtor account              no transaction: a slow answer holds no DB connection
 *   T2  validate, book + store the answer with the key         one transaction: both or neither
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
    private final CoreBankingClient coreBanking;
    private final Booking booking;
    private final OutboxWriter outbox;
    private final SubmissionResponses responses;
    private final CutOffPolicy cutOff;
    private final ProcessingProperties settings;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Counter bookingConflicts;
    private final Counter bookingGaveUp;

    public PaymentService(PaymentRepository payments, IdempotencyStore idempotency, CoreBankingClient coreBanking,
                          Booking booking, OutboxWriter outbox, SubmissionResponses responses, CutOffPolicy cutOff,
                          ProcessingProperties settings, Clock clock, PlatformTransactionManager transactions,
                          MeterRegistry meters) {
        this.payments = payments;
        this.idempotency = idempotency;
        this.coreBanking = coreBanking;
        this.booking = booking;
        this.outbox = outbox;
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
                    return answerFromExisting(existing.get(), fingerprint, clientId, idempotencyKey, instruction);
                }
                if (attempt == CLAIM_ATTEMPTS) {
                    throw keyTaken;
                }
                continue; // the holder rolled back: the key is free again
            }
            return process(clientId, idempotencyKey, paymentId, instruction.debtor().iban().value());
        }
    }

    @Transactional(readOnly = true)
    public Optional<Payment> find(String clientId, UUID id) {
        return payments.findByIdAndClientId(id, clientId);
    }

    /**
     * For the catch-up job: moves on a payment that is waiting, because core banking did not answer, its
     * execution date had not come, or its accounts were busy. Its HTTP answer was given long ago.
     */
    public void advance(UUID paymentId) {
        Payment waiting = payments.findById(paymentId)
                .orElseThrow(() -> new IllegalStateException("payment " + paymentId + " is missing"));
        if (waiting.getStatus().isFinal()) {
            return;
        }
        // The correlation id of the request that created the payment: one search in the logs then shows
        // the payment's whole story, including this later part, and core banking receives the same id.
        String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (waiting.getCorrelationId() != null) {
            MDC.put(CorrelationIdFilter.MDC_KEY, waiting.getCorrelationId());
        }
        try {
            Optional<AccountStatus> account = waiting.getStatus() == PaymentStatus.RECEIVED
                    ? checkDebtor(paymentId, waiting.getDebtorIban())
                    : Optional.empty();
            withConflictRetries(paymentId, () -> tx.execute(status -> {
                Payment payment = payments.findForUpdate(paymentId).orElseThrow();
                moveForward(payment, account, true, clock.instant());
                payments.flush();
                return payment.getStatus();
            }));
        } finally {
            if (previous != null) {
                MDC.put(CorrelationIdFilter.MDC_KEY, previous);
            } else {
                MDC.remove(CorrelationIdFilter.MDC_KEY);
            }
        }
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
            Payment payment = payments.save(Payment.received(paymentId, clientId, instruction, requested,
                    executionDate, MDC.get(CorrelationIdFilter.MDC_KEY), now));
            outbox.paymentCreated(payment, now);
        });
        // Iban.toString() is masked, so this line never holds a full account number.
        log.info("payment {} received: {} from {} to {}, execution date {}", paymentId, instruction.amount(),
                instruction.debtor().iban(), instruction.creditor().iban(), executionDate);
    }

    private SubmissionResult answerFromExisting(IdempotencyRecord record, String fingerprint, String clientId,
                                                String key, PaymentInstruction instruction) {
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
            return process(clientId, key, record.paymentId(), instruction.debtor().iban().value());
        }
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "1");
        throw new ApiProblemException(Problem.REQUEST_IN_PROGRESS,
                "A request with this Idempotency-Key is still being processed. Retry in a second to get its result.",
                Map.of("paymentId", record.paymentId()), headers);
    }

    /** Core banking (no transaction), then T2, retried when another payment changed the same account first. */
    private SubmissionResult process(String clientId, String key, UUID paymentId, String debtorIban) {
        Optional<AccountStatus> account = checkDebtor(paymentId, debtorIban);
        return withConflictRetries(paymentId, () -> tx.execute(status -> finish(clientId, key, paymentId, account, true)))
                // Every attempt lost: answer 202 without booking; the catch-up job books it later.
                .orElseGet(() -> tx.execute(status -> finish(clientId, key, paymentId, account, false)));
    }

    /** Asks core banking, outside any transaction. Empty means "no answer": the payment waits as RECEIVED. */
    private Optional<AccountStatus> checkDebtor(UUID paymentId, String debtorIban) {
        try {
            return Optional.of(coreBanking.accountStatus(debtorIban));
        } catch (CoreBankingUnavailableException e) {
            log.info("payment {}: core banking gave no answer ({}), it waits as RECEIVED", paymentId, e.getMessage());
            return Optional.empty();
        }
    }

    /** One transaction: take the payment as far as it can go now, then store the answer with the key. */
    private SubmissionResult finish(String clientId, String key, UUID paymentId, Optional<AccountStatus> account,
                                    boolean mayBook) {
        Instant now = clock.instant();
        // Locked: the catch-up job may be moving the same payment on (after a takeover, say).
        Payment payment = payments.findForUpdate(paymentId)
                .orElseThrow(() -> new IllegalStateException("payment " + paymentId + " is missing"));
        moveForward(payment, account, mayBook, now);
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

    /** RECEIVED -> VALIDATED (or REJECTED) by core banking's answer, then VALIDATED -> BOOKED when due. */
    private void moveForward(Payment payment, Optional<AccountStatus> account, boolean mayBook, Instant now) {
        if (payment.getStatus() == PaymentStatus.RECEIVED) {
            if (account.isEmpty()) {
                return; // no answer from core banking: stays RECEIVED, the catch-up job asks again
            }
            switch (account.get()) {
                case OPEN -> payment.markValidated(now);
                case BLOCKED -> reject(payment, RejectReason.AC06, now);
                case CLOSED -> reject(payment, RejectReason.AC04, now);
                case UNKNOWN -> reject(payment, RejectReason.AC01, now);
            }
        }
        if (mayBook && payment.getStatus() == PaymentStatus.VALIDATED) {
            if (isDue(payment, now)) {
                booking.book(payment, now);
            } else {
                log.info("payment {} validated, waits for its execution date {}", payment.getId(),
                        payment.getExecutionDate());
            }
        }
    }

    /** A payment is booked on its execution date, not before (future-dated, or received after the cut-off). */
    private boolean isDue(Payment payment, Instant now) {
        return !payment.getExecutionDate().isAfter(cutOff.today(now));
    }

    private static void reject(Payment payment, RejectReason reason, Instant now) {
        payment.reject(reason.statusReason(), now);
        log.info("payment {} rejected by core banking: {}", payment.getId(), reason.statusReason());
    }

    /** Runs one transaction, again on an optimistic-locking conflict. Empty when every attempt lost. */
    private <T> Optional<T> withConflictRetries(UUID paymentId, Supplier<T> transaction) {
        int attempts = settings.bookingAttempts();
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                return Optional.of(transaction.get());
            } catch (ConcurrencyFailureException conflict) {
                // The whole transaction rolled back: no balance, entry or stored answer was written.
                bookingConflicts.increment();
                log.debug("payment {}: attempt {} lost a race on an account, retrying", paymentId, attempt);
                if (attempt < attempts) {
                    pause(attempt);
                }
            }
        }
        bookingGaveUp.increment();
        log.warn("payment {}: accounts still busy after {} attempts, left VALIDATED", paymentId, attempts);
        return Optional.empty();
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
