# p01 · Ledger core (plain Java 21)

A small, framework-free ledger that moves money the way a payments back end must: exactly, atomically,
at most once per request, and without deadlocking when many threads transfer at the same time.
Project 1 of a practice series. No Spring and no database yet: those come in later projects.

## The problem

A ledger has one promise above all others: **money is never created or destroyed**. Every transfer must
take money from one account and give it to another as a single step, even when:

- two requests touch the same accounts at the same instant (race conditions, deadlocks);
- a client times out and sends the same request again (double payment);
- the payer cannot cover the amount plus the fee, or the currencies do not match;
- a support engineer must trace one request through the logs without seeing customer account numbers.

This project builds that core and then **measures** that the promise holds. It runs 10,000 random transfers
on 8 threads across 50 accounts and checks the total before, during and after the run. It also proves the
check has teeth: break the locking on purpose and the tests fail.

## Architecture

```mermaid
flowchart LR
    CLI["SimulationApp<br/>command line"] --> SIM["TransferSimulation<br/>8 workers + 1 auditor"]
    SIM -- "transfer(from, to, money, key)" --> TS["TransferService"]
    SIM -- "totalBalance(EUR)" --> AUD["LedgerAuditor"]
    SIM -. "now, then every 100 ms" .-> WD["DeadlockWatchdog<br/>ThreadMXBean"]
    TS --> IDEM["IdempotencyStore<br/>key → first result"]
    TS --> FEE["FeeCalculator<br/>flat · percentage · tiered"]
    TS --> LOCKS["AccountLocks<br/>ascending account id"]
    AUD --> LOCKS
    TS --> AR[("AccountRepository")]
    TS --> LR[("LedgerRepository")]
    AUD --> AR
    TS -. "1 INFO line per call, corrId in MDC" .-> LOG[["logs/transfers.log"]]
```

One transfer, with a flat fee of EUR 0.50:

```mermaid
sequenceDiagram
    autonumber
    participant C as Caller
    participant T as TransferService
    participant I as IdempotencyStore
    participant F as FeeCalculator
    participant L as AccountLocks
    participant R as Repositories
    C->>T: transfer(Alice, Bob, EUR 10.00, "k-1")
    T->>T: put a correlation id in the MDC, validate the arguments
    T->>I: executeOnce("k-1", request)
    alt this key already moved money for this request
        I-->>T: the first TransferResult (nothing moves)
    else new key
        I->>T: post the transfer
        T->>F: feeFor(EUR 10.00)
        F-->>T: EUR 0.50
        T->>R: load both accounts, check currencies
        T->>L: lock Alice, Bob and the fee account, in ascending id order
        T->>T: phase 1: build 4 entries, compute every new balance (may refuse)
        T->>R: phase 2: save the balances, append the entries
        T->>L: unlock in reverse order
    end
    T->>T: write one INFO line (accounts masked), remove the correlation id
    T-->>C: TransferResult
```

| Package | What it does |
|---|---|
| `model` | `Money` (BigDecimal + ISO-4217 currency, scale rules, 18-digit cap), `AccountId` (masked `toString`), `Account`, `LedgerEntry`: immutable records that validate themselves |
| `fee` | `FeeCalculator` strategy with `FlatFee`, `PercentageFee` (HALF_EVEN) and `TieredFee` (bands that delegate to other calculators) |
| `store` | Repository interfaces plus thread-safe in-memory implementations, ready to be swapped for a database |
| `service` | `TransferService` (validation, idempotency, ordered locking, two-phase posting, logging), `AccountLocks`, `IdempotencyStore`, `LedgerAuditor` |
| `sim` | `TransferSimulation` (workers, live auditor, deadlock watchdog), `SimulationApp` (command line), `DeadlockWatchdog` |
| `exception` | One exception per business error, each carrying an `ErrorCode` |

The plain-language walkthrough, the reasons behind every decision and a glossary are in
[STUDY_GUIDE.md](STUDY_GUIDE.md).

## Stack

| | Version | Used for |
|---|---|---|
| Java | 21 | records, pattern matching, `Thread.ofPlatform()` builders |
| Maven | tested with 3.10.0 | build, tests, coverage, run |
| JUnit 5 + AssertJ | 5.14.5 / 3.27.7 | tests, including parameterised boundary tests |
| SLF4J + Logback | 2.0.20 / 1.6.8 | logging API + implementation (runtime scope only) |
| JaCoCo | 0.8.16 | coverage report and a 90 % line-coverage gate |
| exec-maven-plugin | 3.8.0 | the run command |

## Setup and run

Needs JDK 21 and Maven on the `PATH`. From the repository root:

```powershell
cd p01-ledger-core
```

**1. Setup.** This compiles, runs all 171 tests and fails if line coverage drops below 90 %:

```powershell
mvn clean verify
```

**2. Run.** This runs the spec's experiment: 10,000 transfers, 8 threads, 50 accounts, tiered fees:

```powershell
mvn -q compile exec:java
```

Example output (one run; posted/refused counts and timings differ slightly from run to run):

```text
Ledger concurrency simulation
  accounts         : 50 customer accounts x EUR 10000.00, plus 1 fee account
  workload         : 10,000 random transfers (seed 42) of EUR 0.01 to 2000.00 on 8 threads, fees TIERED
  posted           : 9,222
  rejected (funds) : 778
  rejected (other) : 0
  elapsed          : 366.4 ms (27,292 requests/s, posted or rejected)
  opening total    : EUR 500000.00
  closing total    : EUR 500000.00
  fees collected   : EUR 15696.58
  mid-run audits   : 27 consistent snapshots, 0 differed from the opening total
  deadlock         : none found in 4 checks of the JVM; all 8 worker threads finished
  INVARIANT HELD   : YES
  transfer log     : logs/transfers.log (one line per transfer, accounts masked)
```

Reports land in `target/site/jacoco/index.html` (coverage) and `target/surefire-reports/` (tests).

## Usage

### Command-line options

| Option | Default | Meaning |
|---|---|---|
| `--transfers N` | 10000 | number of random transfers |
| `--threads N` | 8 | worker threads |
| `--accounts N` | 50 | customer accounts, EUR 10,000.00 each |
| `--seed N` | 42 | random seed: the same seed gives the same requests (not the same thread timing) |
| `--fees MODE` | tiered | `none`, `flat` (EUR 0.50), `percentage` (0.2 %), `tiered` (up to 100.00: 0.10; up to 1,000.00: 0.2 %; above: 2.50) |

In PowerShell, quote the whole `-D` argument, otherwise PowerShell splits it at the dot:

```powershell
mvn -q compile exec:java "-Dexec.args=--transfers 20000 --threads 16 --fees none"
```

In bash: `mvn -q compile exec:java -Dexec.args="--transfers 20000 --threads 16 --fees none"`.

The program's exit codes:

- `0`: the invariant held.
- `1`: it did not, or the run failed (deadlock, timeout or unexpected error; the exception is printed).
- `2`: bad arguments (an error and the usage are printed).

On Windows, `mvn.cmd` turns every non-zero code into `1`: its script sets `ERROR_CODE=1` on any error.
Measured with `--threads 0`, the program exits with 2 when started with `java` directly, and with 1
through `mvn`. A Windows script that needs the exact code should start the class with `java`.

### As a library

```java
AccountRepository accounts = new InMemoryAccountRepository();
AccountId alice = AccountId.of("100000000001");
AccountId bob = AccountId.of("100000000002");
AccountId fees = AccountId.of("900000000000");
accounts.save(Account.open(alice, Money.of("100.00", "EUR")));
accounts.save(Account.open(bob, Money.of("0.00", "EUR")));
accounts.save(Account.open(fees, Money.of("0.00", "EUR")));

TransferService service = new TransferService(accounts, new InMemoryLedgerRepository(), new AccountLocks(),
        new FlatFee(Money.of("0.50", "EUR")), fees, Clock.systemUTC());

TransferResult result = service.transfer(alice, bob, Money.of("10.00", "EUR"), "invoice-2026-001");
// Alice 89.50, Bob 10.00, fee account 0.50. result.entries() holds 4 entries:
//   -10.00 Alice / +10.00 Bob under reference T00000001, -0.50 Alice / +0.50 fees under T00000001/FEE.
// Calling transfer again with "invoice-2026-001" returns the same result and moves nothing.
```

### Reading the transfer log

Each run rewrites `logs/transfers.log` (git-ignored) with one line per request. Accounts are always
masked to the last 4 digits, and each line carries the correlation id of its request:

```text
2026-12-09 06:50:50.820 INFO  [sim-1-worker-2] corrId=9d885030-250f-42be-9614-4008a3bcff33 TransferService - transfer POSTED transferId=T00000002 key=SIM-1 from=****0023 to=****0003 amount=EUR 945.32 fee=EUR 1.89
2026-12-09 06:50:50.867 INFO  [sim-1-worker-1] corrId=bcf777a7-c0c8-4734-b420-0a71e26af467 TransferService - transfer REJECTED code=INSUFFICIENT_FUNDS key=SIM-472 from=****0029 to=****0026 amount=EUR 813.91 reason="INSUFFICIENT_FUNDS: account ****0029 has EUR 513.51 but needs EUR 815.54"
```

```powershell
Select-String -Path logs\transfers.log -Pattern 'REJECTED' | Select-Object -First 5
```

## Measured results

Measured on one laptop: AMD Ryzen 7 6800H (16 logical processors), 15.2 GB RAM, Windows 11 Home,
JDK 21.0.12.1 (Eclipse Adoptium), Maven 3.10.0. Every number below was produced by the command next to it.

### Tests and coverage: `mvn clean verify`

**171 tests, 0 failures, 0 skipped.** The full clean build took 10.0 s.

| Coverage (JaCoCo) | Covered | Ratio |
|---|---|---|
| Lines | 530 / 549 | **96.5 %** |
| Branches | 165 / 182 | 90.7 % |
| `model`, `fee`, `exception`, `store` packages | all lines | 100 % |
| `service` package | 156 / 157 lines | 99.4 % |
| `sim` package | 191 / 209 lines | 91.4 % |

| Test class | Tests | What it checks |
|---|---|---|
| `MoneyTest` | 44 | scale rules per currency (EUR 2, JPY 0, BHD 3 decimals), 18-digit cap, hostile exponents, exact sums where `double` drifts, HALF_EVEN vs HALF_UP |
| `AccountIdTest` | 16 | format rules, masking to the last 4, masked `toString` inside records, sort order |
| `AccountTest` | 7 | immutability, no overdraft (one cent over the balance is refused), currency checks |
| `LedgerEntryTest` | 6 | required fields, no zero-amount entries, debit sign |
| `FeeCalculatorTest` | 28 | flat, percentage (HALF_EVEN, also JPY and BHD) and tiered fees at every band boundary; invalid schedules |
| `TransferServiceTest` | 34 | happy path; zero, negative, whole-balance, one-cent-over and very large amounts; all-or-nothing on failure; currencies; fees as separate entries; broken fee calculators |
| `IdempotencyTest` | 5 | a retry returns the same result and moves money once; a key reused for another transfer is refused; a failure frees the key; 200 rounds of 8 racing threads give exactly 1 transfer per key |
| `IdempotencyStoreTest` | 2 | a duplicate waiting on a first attempt that fails gets the same exception or error, and the key is freed |
| `TransferLoggingTest` | 7 | exactly one line per call; correlation id in the MDC and cleaned up; no full account number; REJECTED, REPLAYED and FAILED lines; an invalid key is never logged |
| `AccountLocksTest` | 3 | 2 × 100,000 opposite-order lock requests: no deadlock, no lost update; locks released after an exception |
| `LedgerAuditorTest` | 1 | totals per currency |
| `ConcurrencyTest` | 4 | the spec's experiment for each fee mode (below) |
| `DeadlockWatchdogTest` | 3 | negative control: a real deadlock is detected; a stale deadlock from another run is not blamed on a new one |
| `SimulationAppTest` | 11 | the command line: report, `--help`, bad arguments return exit code 2 |

The five test classes that start threads (`IdempotencyStoreTest`, `IdempotencyTest`, `ConcurrencyTest`,
`DeadlockWatchdogTest`, `AccountLocksTest`, 17 tests together) were run 5 more times in a row to look for
flaky timing: **85 of 85 passed**.

### The concurrency run: `scripts\measure.ps1`

10,000 random transfers, 8 threads, 50 accounts (EUR 500,000.00 in total), seed 42. There were 5 runs per
fee mode, each in a fresh JVM:

| Fee mode | Posted | Refused (funds) | Refused (other) | Elapsed, median (fastest to slowest) | Requests/s, median | Mid-run audits | Invariant held |
|---|---|---|---|---|---|---|---|
| tiered (default) | 9,128 to 9,199 | 801 to 872 | 0 | **366.2 ms** (351.6 to 385.7) | 27,310 | 221 snapshots, 0 differences | **5 of 5** |
| none | 9,147 to 9,203 | 797 to 853 | 0 | **302.7 ms** (287.1 to 313.8) | 33,034 | 205 snapshots, 0 differences | **5 of 5** |

- **The total never changed.** It was EUR 500,000.00 at the start and at the end of all 10 runs, and in
  all 426 consistent snapshots the auditor took while transfers were running.
- **No deadlock.** The watchdog asked the JVM straight away and every 100 ms, found none, and all 8
  workers finished in every run. `ConcurrencyTest` checks the same for all four fee modes and also
  reconciles every account (opening balance + its ledger entries = current balance) and every posting
  (debits + credits = 0).
- **Logs.** Each run wrote 10,000 lines, one per request. In all 100,000 lines there were 0 without a
  correlation id and **0 full account numbers**.
- **Fees cost time.** With tiered fees the median run took 21 % longer than without fees. Every transfer
  then also locks the one fee account, so all of them compete for that lock, and each writes two more
  entries and one more balance. This experiment does not separate those causes.

### Do the tests catch real bugs? `scripts\mutation-check.ps1`

The script breaks the code on purpose, one way at a time, and runs `ConcurrencyTest` 3 times (4 fee modes
each, so 12 trials per mutant). It restores the source afterwards.

| Deliberate bug | Result |
|---|---|
| Locks taken in caller order instead of ascending account id | **12 of 12 trials stopped with DEADLOCK detected**. In 11 of them the auditor thread was one of the deadlocked threads. |
| No account locks at all | **12 of 12 trials failed the total**: closing totals from EUR 493,844.55 to EUR 560,802.07 instead of EUR 500,000.00 |

The first version of the watchdog had a flaw, and this check exposed it. A deadlocked thread never ends,
so threads deadlocked by one run were still reported by every later run in the same JVM. Thread names are
now unique per run (`sim-<run>-worker-N`). A regression test plants stale deadlocked threads and checks
that a new run ignores them. With the old behaviour that test fails with
`DEADLOCK between threads [sim-0-worker-1, sim-0-worker-2]`.

### Limitations

- **One JVM, in memory.** Nothing survives a restart. The locks only work inside one process: several
  service instances would need database row locks (`SELECT … FOR UPDATE` in id order) or optimistic
  locking. Idempotency keys live in memory and never expire. The lock table grows by one lock per account
  ever used.
- **The fee account is a hot spot**: every fee-charging transfer locks it (see the 21 % above).
- **The timings are not a benchmark.** They come from one laptop and 5 runs per mode, each a fresh JVM with
  JIT warm-up included. Each run also includes writing 10,000 log lines through Logback's file appender,
  which writes one line at a time, so logging is itself a shared resource. We did not measure its share.
  Compare the two rows with each other, not with other machines.
- **What the evidence covers.** The auditor pauses 1 ms between snapshots but must wait for all 51 locks
  each time, so it took 37 to 50 consistent snapshots per run; the end state is checked in full. A passing
  concurrency test shows the bug did not happen in the thread interleavings that ran. The correctness argument is the lock ordering (see the study
  guide), and the mutation check shows the test fails when that argument is broken.
- **Runs are not repeatable to the transfer.** The seed fixes the 10,000 requests, not the thread timing,
  so the split between posted and refused differs from run to run.
- **Partial reads.** While a transfer is being posted, a reader of the in-memory ledger could see 2 of its
  4 entries. Balances are only guaranteed consistent when read under the locks, as the auditor does.
  A database transaction would hide uncommitted entries.
- **Scope.** One currency per transfer (no FX), amounts up to 18 digits, no overdrafts, the sender pays
  the fee. Transfer ids come from an in-memory counter and can have gaps.
- **Not covered by tests:** `SimulationApp.main` (it calls `System.exit`), the simulation's timeout and
  worker-failure branches, and one defensive line in `IdempotencyStore`. The deadlock branch only runs
  in the mutation check.

## Project layout

```text
p01-ledger-core/
├── pom.xml                         build, dependencies, JaCoCo gate (90 % lines), run command
├── README.md
├── STUDY_GUIDE.md                  walkthrough, decisions, glossary, interview questions
├── config/logback.xml              transfer log → logs/transfers.log (kept out of the jar on purpose)
├── scripts/
│   ├── measure.ps1                 reproduces the concurrency-run table
│   └── mutation-check.ps1          reproduces the "do the tests catch real bugs" table
└── src/
    ├── main/java/com/example/ledger/
    │   ├── model/       Money, AccountId, Account, LedgerEntry
    │   ├── fee/         FeeCalculator, FlatFee, PercentageFee, TieredFee
    │   ├── exception/   ErrorCode, LedgerException and one subclass per business error
    │   ├── store/       AccountRepository, LedgerRepository and their in-memory versions
    │   ├── service/     TransferService, AccountLocks, IdempotencyStore, LedgerAuditor,
    │   │                TransferRequest, TransferResult
    │   └── sim/         TransferSimulation, SimulationApp, DeadlockWatchdog
    ├── test/java/com/example/ledger/     171 tests, same packages as the code
    └── test/resources/logback-test.xml   service log off in tests (TransferLoggingTest captures it)
```

All data is synthetic: the account numbers are made up (`100000000001`…, fee account `900000000000`), and
so is the fee schedule.
