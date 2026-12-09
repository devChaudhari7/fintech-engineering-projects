package com.example.ledger.service;

import com.example.ledger.exception.AccountNotFoundException;
import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.exception.InvalidTransferException;
import com.example.ledger.exception.LedgerException;
import com.example.ledger.fee.FeeCalculator;
import com.example.ledger.model.Account;
import com.example.ledger.model.AccountId;
import com.example.ledger.model.LedgerEntry;
import com.example.ledger.model.Money;
import com.example.ledger.store.AccountRepository;
import com.example.ledger.store.LedgerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Moves money between two accounts: atomically, at most once per idempotency key, and without deadlocking
 * when thousands of transfers run at the same time.
 *
 * <p>What one call does:
 * <ol>
 *   <li>Puts a correlation id in the MDC, so every log line of this call can be found with one search.</li>
 *   <li>Validates the request: two different accounts, a positive amount, a usable idempotency key.</li>
 *   <li>Idempotency: if this key already moved money, returns that first result and stops.</li>
 *   <li>Calculates the fee. It is a pure function of the amount, so it runs before any lock is taken.</li>
 *   <li>Locks every account whose balance changes, in ascending id order (2 accounts, 3 with a fee).</li>
 *   <li>Phase 1 checks every rule and computes the new balances; phase 2 writes them. Nothing in phase 2
 *       can fail, so a transfer is all-or-nothing.</li>
 *   <li>Unlocks, then writes exactly one log line. Logging is I/O, so it never happens inside the locks.</li>
 * </ol>
 *
 * <p>The service has no mutable state other than thread-safe fields (the idempotency store and an atomic
 * counter), so one instance can be shared by every thread, like a Spring singleton bean.
 */
public final class TransferService {

    /** MDC key for the correlation id; the log pattern prints it with %X{corrId}. */
    public static final String CORRELATION_ID = "corrId";

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);

    /** Letters, digits and . _ : - only. The key is written to the log, so it must not carry a line break. */
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private final AccountRepository accounts;
    private final LedgerRepository ledger;
    private final AccountLocks locks;
    private final FeeCalculator feeCalculator;
    private final AccountId feeAccountId;
    private final Clock clock;
    private final IdempotencyStore idempotency = new IdempotencyStore();
    private final AtomicLong transferSequence = new AtomicLong();

    /**
     * @param locks the lock table shared with everything else that locks accounts (the auditor), so that all
     *              of them follow the same ordering rule on the same locks
     * @param clock injected instead of calling Instant.now(), so tests can fix the time
     */
    public TransferService(AccountRepository accounts, LedgerRepository ledger, AccountLocks locks,
                           FeeCalculator feeCalculator, AccountId feeAccountId, Clock clock) {
        this.accounts = Objects.requireNonNull(accounts, "accounts must not be null");
        this.ledger = Objects.requireNonNull(ledger, "ledger must not be null");
        this.locks = Objects.requireNonNull(locks, "locks must not be null");
        this.feeCalculator = Objects.requireNonNull(feeCalculator, "feeCalculator must not be null");
        this.feeAccountId = Objects.requireNonNull(feeAccountId, "feeAccountId must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        // Misconfiguration should fail at start-up, not on the first customer payment at 3 a.m.
        if (accounts.findById(feeAccountId).isEmpty()) {
            throw new IllegalStateException("fee account " + feeAccountId + " does not exist");
        }
    }

    /**
     * Transfers {@code amount} from one account to another, plus the fee from the payer to the fee account.
     *
     * @throws InvalidTransferException  missing or invalid arguments
     * @throws AccountNotFoundException  an account does not exist
     * @throws CurrencyMismatchException the amount and an account are in different currencies
     * @throws com.example.ledger.exception.InsufficientFundsException the payer cannot cover amount + fee
     * @throws com.example.ledger.exception.IdempotencyKeyConflictException the key belongs to another transfer
     */
    public TransferResult transfer(AccountId from, AccountId to, Money amount, String idempotencyKey) {
        // Whoever puts the correlation id into the MDC removes it. If the caller (a web filter, a message
        // listener) already set one, we use it and leave it in place for the caller to clean up.
        boolean ownsCorrelationId = MDC.get(CORRELATION_ID) == null;
        if (ownsCorrelationId) {
            MDC.put(CORRELATION_ID, UUID.randomUUID().toString());
        }
        try {
            TransferRequest request = validate(from, to, amount, idempotencyKey);
            IdempotencyStore.Outcome outcome =
                    idempotency.executeOnce(idempotencyKey, request, () -> post(request, idempotencyKey));
            logOutcome(outcome);
            return outcome.result();
        } catch (LedgerException e) {
            // A business rejection is an expected outcome: INFO, not ERROR. Accounts print masked.
            log.info("transfer REJECTED code={} key={} from={} to={} amount={} reason=\"{}\"",
                    e.code(), loggable(idempotencyKey), from, to, amount, e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            // Anything else is a bug: ERROR, with the stack trace (the exception is the last argument).
            log.error("transfer FAILED key={} from={} to={} amount={}",
                    loggable(idempotencyKey), from, to, amount, e);
            throw e;
        } finally {
            if (ownsCorrelationId) {
                // Pool threads are reused: a forgotten MDC value would leak into the next request's log lines.
                MDC.remove(CORRELATION_ID);
            }
        }
    }

    private static TransferRequest validate(AccountId from, AccountId to, Money amount, String key) {
        if (from == null || to == null) {
            throw new InvalidTransferException("both accounts are required");
        }
        if (amount == null) {
            throw new InvalidTransferException("an amount is required");
        }
        if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new InvalidTransferException("idempotency key must be 1-64 characters from A-Z a-z 0-9 . _ : -");
        }
        if (!amount.isPositive()) {
            throw new InvalidTransferException("amount must be positive, got " + amount);
        }
        if (from.equals(to)) {
            throw new InvalidTransferException("cannot transfer from account " + from + " to itself");
        }
        return new TransferRequest(from, to, amount);
    }

    private TransferResult post(TransferRequest request, String idempotencyKey) {
        Money amount = request.amount();
        Money fee = feeCalculator.feeFor(amount);
        if (!fee.currency().equals(amount.currency()) || fee.isNegative()) {
            throw new IllegalStateException("fee calculator returned " + fee + " for " + amount);
        }
        // An account's currency never changes, so these checks need no lock. Running them first also means a
        // mistyped account number never creates a lock entry.
        requireCurrency(load(request.from()), amount);
        requireCurrency(load(request.to()), amount);

        List<AccountId> changing = new ArrayList<>(List.of(request.from(), request.to()));
        if (fee.isPositive()) {
            changing.add(feeAccountId);
        }
        return locks.withLocks(changing, () -> postWhileLocked(request, fee, idempotencyKey));
    }

    /** Runs while every account of the transfer is locked: no other thread can change their balances. */
    private TransferResult postWhileLocked(TransferRequest request, Money fee, String idempotencyKey) {
        // Ids are unique but can have gaps (a refused transfer still used a number), like database sequences.
        String transferId = "T%08d".formatted(transferSequence.incrementAndGet());
        Instant postedAt = clock.instant();
        Money amount = request.amount();

        // Phase 1a: the ledger entries. Debits are negative, credits positive; each pair adds up to zero.
        List<LedgerEntry> entries = new ArrayList<>(4);
        entries.add(new LedgerEntry(transferId + "-1", request.from(), amount.negate(), postedAt, transferId));
        entries.add(new LedgerEntry(transferId + "-2", request.to(), amount, postedAt, transferId));
        if (fee.isPositive()) {
            // The fee is its own pair of entries, so a statement shows "transfer" and "fee" as separate lines.
            String feeReference = transferId + "/FEE";
            entries.add(new LedgerEntry(transferId + "-3", request.from(), fee.negate(), postedAt, feeReference));
            entries.add(new LedgerEntry(transferId + "-4", feeAccountId, fee, postedAt, feeReference));
        }

        // Phase 1b: each account's new balance is derived from the entries (its net change), so balances and
        // ledger can never disagree. Account.debit refuses to go below zero: that is where
        // InsufficientFundsException comes from. Nothing has been saved yet.
        Map<AccountId, Money> netChange = new LinkedHashMap<>();
        for (LedgerEntry entry : entries) {
            netChange.merge(entry.accountId(), entry.amount(), Money::plus);
        }
        List<Account> updated = new ArrayList<>(netChange.size());
        for (Map.Entry<AccountId, Money> change : netChange.entrySet()) {
            Account current = load(change.getKey()); // read again now that we hold the lock
            Money net = change.getValue();
            if (net.isNegative()) {
                updated.add(current.debit(net.negate()));
            } else if (net.isPositive()) {
                updated.add(current.credit(net));
            }
        }

        // Phase 2: commit. Plain in-memory writes that cannot fail, so either phase 1 threw and nothing
        // changed, or all of this happens. A database gives the same guarantee with a transaction.
        updated.forEach(accounts::save);
        ledger.append(entries);
        return new TransferResult(transferId, idempotencyKey, request.from(), request.to(), amount, fee,
                entries, postedAt, MDC.get(CORRELATION_ID));
    }

    private Account load(AccountId id) {
        return accounts.findById(id).orElseThrow(() -> new AccountNotFoundException(id));
    }

    private static void requireCurrency(Account account, Money amount) {
        if (!account.currency().equals(amount.currency())) {
            throw new CurrencyMismatchException("account %s holds %s, transfer is %s"
                    .formatted(account.id(), account.currency().getCurrencyCode(), amount));
        }
    }

    private static void logOutcome(IdempotencyStore.Outcome outcome) {
        TransferResult result = outcome.result();
        if (outcome.replayed()) {
            log.info("transfer REPLAYED transferId={} key={} originalCorrId={} (no money moved)",
                    result.transferId(), result.idempotencyKey(), result.correlationId());
        } else {
            log.info("transfer POSTED transferId={} key={} from={} to={} amount={} fee={}",
                    result.transferId(), result.idempotencyKey(), result.from(), result.to(),
                    result.amount(), result.fee());
        }
    }

    /** A key that failed validation may contain anything, including a line break: never log it raw. */
    private static String loggable(String key) {
        return key != null && IDEMPOTENCY_KEY.matcher(key).matches() ? key : "<invalid>";
    }
}
