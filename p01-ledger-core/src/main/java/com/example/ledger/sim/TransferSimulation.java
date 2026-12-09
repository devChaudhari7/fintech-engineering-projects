package com.example.ledger.sim;

import com.example.ledger.exception.InsufficientFundsException;
import com.example.ledger.exception.LedgerException;
import com.example.ledger.fee.FeeCalculator;
import com.example.ledger.fee.FlatFee;
import com.example.ledger.fee.PercentageFee;
import com.example.ledger.fee.TieredFee;
import com.example.ledger.model.Account;
import com.example.ledger.model.AccountId;
import com.example.ledger.model.Money;
import com.example.ledger.service.AccountLocks;
import com.example.ledger.service.LedgerAuditor;
import com.example.ledger.service.TransferRequest;
import com.example.ledger.service.TransferService;
import com.example.ledger.store.AccountRepository;
import com.example.ledger.store.InMemoryAccountRepository;
import com.example.ledger.store.InMemoryLedgerRepository;
import com.example.ledger.store.LedgerRepository;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;

/**
 * The concurrency experiment from the spec: many random transfers on several threads at once, while an
 * auditor thread keeps checking that the total money in the system never changes and the main thread
 * watches for deadlock.
 *
 * <p>SimulationApp (the run command) and ConcurrencyTest (the proof in the test suite) both use this class,
 * so the numbers reported in the README come from the same code the tests verify.
 */
public final class TransferSimulation {

    /**
     * Every thread a simulation starts is named {@code sim-<run number>-...}, for example sim-1-worker-3 and
     * sim-1-auditor. The shared "sim-" start lets a test check all simulations at once; the run number keeps
     * one simulation from blaming another for a deadlock (a deadlocked thread never ends, so it would still be
     * reported long after its own simulation was over).
     */
    public static final String THREAD_PREFIX = "sim-";
    private static final AtomicInteger RUN_NUMBERS = new AtomicInteger();

    private static final Currency EUR = Money.currency("EUR");
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final long AUDIT_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    public enum FeeMode { NONE, FLAT, PERCENTAGE, TIERED }

    /** What to run. {@link #defaults()} are the spec's numbers: 50 accounts, 8 threads, 10,000 transfers. */
    public record Config(int accounts, int threads, int transfers, long seed, FeeMode fees) {

        public static final Money OPENING_BALANCE = Money.of("10000.00", "EUR");
        public static final Money MAX_TRANSFER = Money.of("2000.00", "EUR");

        public Config {
            if (accounts < 2) {
                throw new IllegalArgumentException("need at least 2 accounts, got " + accounts);
            }
            if (threads < 1) {
                throw new IllegalArgumentException("need at least 1 thread, got " + threads);
            }
            if (transfers < 0) {
                throw new IllegalArgumentException("transfers must not be negative, got " + transfers);
            }
            Objects.requireNonNull(fees, "fees must not be null");
        }

        public static Config defaults() {
            return new Config(50, 8, 10_000, 42L, FeeMode.TIERED);
        }

        public Config withFees(FeeMode newFees) {
            return new Config(accounts, threads, transfers, seed, newFees);
        }
    }

    /**
     * What happened. Only built for a run that finished: a deadlock or a timeout throws instead.
     *
     * @param deadlockChecks how many times the JVM was asked about deadlocked threads while the workers ran
     */
    public record Report(Config config, int posted, int rejectedForFunds, int rejectedOther, Duration elapsed,
                         Money openingTotal, Money closingTotal, Money feesCollected,
                         int auditSnapshots, int auditMismatches, int deadlockChecks) {

        /** The total never changed: equal at the end, and in every snapshot taken while transfers ran. */
        public boolean invariantHeld() {
            return closingTotal.equals(openingTotal) && auditMismatches == 0;
        }

        /** Requests handled per second, refused ones included: each one still went through the service. */
        public double requestsPerSecond() {
            double seconds = elapsed.toNanos() / 1_000_000_000.0;
            return seconds == 0 ? 0 : (posted + rejectedForFunds + rejectedOther) / seconds;
        }
    }

    private final Config config;
    private final InMemoryAccountRepository accounts = new InMemoryAccountRepository();
    private final InMemoryLedgerRepository ledger = new InMemoryLedgerRepository();
    private final AccountId feeAccountId = AccountId.of("900000000000");
    private final List<AccountId> customerIds;
    private final TransferService service;
    private final LedgerAuditor auditor;
    private final String threadPrefix;

    public TransferSimulation(Config config) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.threadPrefix = THREAD_PREFIX + RUN_NUMBERS.incrementAndGet() + "-";
        // Synthetic 12-digit account numbers 100000000001, 100000000002, ... Fixed width, so the String order
        // used for locking matches the numeric order (not needed for correctness, just easier to read).
        this.customerIds = IntStream.rangeClosed(1, config.accounts())
                .mapToObj(i -> AccountId.of("1%011d".formatted(i)))
                .toList();
        customerIds.forEach(id -> accounts.save(Account.open(id, Config.OPENING_BALANCE)));
        accounts.save(Account.open(feeAccountId, Money.zero(EUR)));

        AccountLocks locks = new AccountLocks(); // shared: transfers and audits must use the same locks
        this.service = new TransferService(accounts, ledger, locks, feeCalculator(config.fees()), feeAccountId,
                Clock.systemUTC());
        this.auditor = new LedgerAuditor(accounts, locks);
    }

    /**
     * Runs every transfer and returns the report; throws if the workers deadlock or time out. Call it once per
     * instance: a second run would replay the first run's idempotency keys instead of moving money.
     */
    public Report run() throws InterruptedException {
        List<TransferRequest> requests = randomRequests();
        Money openingTotal = auditor.totalBalance(EUR);

        LongAdder posted = new LongAdder();          // LongAdder: a counter built for many writing threads
        LongAdder rejectedForFunds = new LongAdder();
        LongAdder rejectedOther = new LongAdder();
        CountDownLatch startGun = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(config.threads(), daemonThreads(threadPrefix + "worker-"));
        List<Future<Void>> results = new ArrayList<>();
        for (int w = 0; w < config.threads(); w++) {
            int firstRequest = w;
            Callable<Void> worker = () -> {
                startGun.await(); // every worker starts at the same moment, for maximum contention
                // Worker w handles requests w, w + threads, w + 2 * threads, ...: an even split.
                for (int i = firstRequest; i < requests.size(); i += config.threads()) {
                    TransferRequest request = requests.get(i);
                    try {
                        service.transfer(request.from(), request.to(), request.amount(), "SIM-" + i);
                        posted.increment();
                    } catch (InsufficientFundsException e) {
                        rejectedForFunds.increment();
                    } catch (LedgerException e) {
                        rejectedOther.increment();
                    }
                }
                return null;
            };
            results.add(workers.submit(worker));
        }
        workers.shutdown(); // accept no new tasks; the submitted ones keep running

        // The auditor takes consistent totals for as long as the workers run.
        AtomicBoolean auditing = new AtomicBoolean(true);
        LongAdder snapshots = new LongAdder();
        LongAdder mismatches = new LongAdder();
        AtomicReference<Throwable> auditorFailure = new AtomicReference<>();
        Thread auditorThread = Thread.ofPlatform().name(threadPrefix + "auditor").daemon().start(() -> {
            try {
                while (auditing.get()) {
                    if (!auditor.totalBalance(EUR).equals(openingTotal)) {
                        mismatches.increment();
                    }
                    snapshots.increment();
                    LockSupport.parkNanos(AUDIT_PAUSE_NANOS);
                }
            } catch (RuntimeException | Error e) {
                auditorFailure.set(e);
            }
        });

        long started = System.nanoTime();
        startGun.countDown();
        // Ask the JVM whether any thread of THIS run is deadlocked: straight away, then every 100 ms until the
        // workers finish. A deadlock never resolves itself, so waiting longer would only hide it.
        long deadline = started + TIMEOUT.toNanos();
        boolean finished = false;
        List<String> deadlocked = List.of();
        int deadlockChecks = 0;
        while (!finished && deadlocked.isEmpty() && System.nanoTime() < deadline) {
            deadlocked = DeadlockWatchdog.deadlockedThreads(threadPrefix);
            deadlockChecks++;
            if (deadlocked.isEmpty()) {
                finished = workers.awaitTermination(100, TimeUnit.MILLISECONDS);
            }
        }
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        auditing.set(false);
        if (!finished) {
            workers.shutdownNow();
            throw new IllegalStateException(deadlocked.isEmpty()
                    ? "simulation did not finish within " + TIMEOUT.toSeconds() + " s"
                    : "DEADLOCK between threads " + deadlocked);
        }
        auditorThread.join();
        rethrowFailures(results, auditorFailure.get());

        Money closingTotal = auditor.totalBalance(EUR);
        Money feesCollected = accounts.findById(feeAccountId).orElseThrow().balance();
        return new Report(config, posted.intValue(), rejectedForFunds.intValue(), rejectedOther.intValue(), elapsed,
                openingTotal, closingTotal, feesCollected, snapshots.intValue(), mismatches.intValue(), deadlockChecks);
    }

    public Config config() {
        return config;
    }

    public AccountRepository accounts() {
        return accounts;
    }

    public LedgerRepository ledger() {
        return ledger;
    }

    public List<AccountId> customerIds() {
        return customerIds;
    }

    public AccountId feeAccountId() {
        return feeAccountId;
    }

    /** The same seed always produces the same requests, so a run can be repeated exactly. */
    private List<TransferRequest> randomRequests() {
        SplittableRandom random = new SplittableRandom(config.seed());
        long maxCents = Config.MAX_TRANSFER.amount().movePointRight(2).longValueExact();
        List<TransferRequest> requests = new ArrayList<>(config.transfers());
        for (int i = 0; i < config.transfers(); i++) {
            int from = random.nextInt(customerIds.size());
            int to = random.nextInt(customerIds.size() - 1);
            if (to >= from) {
                to++; // skip the payer: every other account is equally likely
            }
            Money amount = Money.ofMinor(random.nextLong(1, maxCents + 1), EUR);
            requests.add(new TransferRequest(customerIds.get(from), customerIds.get(to), amount));
        }
        return requests;
    }

    static FeeCalculator feeCalculator(FeeMode mode) {
        return switch (mode) {
            case NONE -> FeeCalculator.NONE;
            case FLAT -> new FlatFee(Money.of("0.50", "EUR"));
            case PERCENTAGE -> PercentageFee.of("0.002");
            case TIERED -> new TieredFee(List.of(
                    new TieredFee.Tier(Money.of("100.00", "EUR"), new FlatFee(Money.of("0.10", "EUR"))),
                    new TieredFee.Tier(Money.of("1000.00", "EUR"), PercentageFee.of("0.002"))),
                    new FlatFee(Money.of("2.50", "EUR")));
        };
    }

    private static ThreadFactory daemonThreads(String prefix) {
        // Daemon threads cannot keep the JVM alive, so even a deadlocked run could still exit.
        return Thread.ofPlatform().name(prefix, 1).daemon().factory();
    }

    private static void rethrowFailures(List<Future<Void>> results, Throwable auditorFailure)
            throws InterruptedException {
        for (Future<Void> result : results) {
            try {
                result.get();
            } catch (ExecutionException e) {
                throw new IllegalStateException("a simulation worker failed unexpectedly", e.getCause());
            }
        }
        if (auditorFailure != null) {
            throw new IllegalStateException("the auditor thread failed unexpectedly", auditorFailure);
        }
    }
}
