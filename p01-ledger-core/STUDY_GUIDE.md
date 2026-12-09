# Study guide · p01 ledger core

How to use this guide:

- **Section 1** is the walkthrough. Read it with the code open.
- **Section 2** answers "why did you…?" for each decision.
- **Sections 3 and 4** are the glossary and the interview questions.
- **Section 5** has exercises; **section 6** has the resume bullets.

Every number quoted here was measured; the README says how.

---

## 1. Walkthrough in plain language

### 1.1 The words

- **Account**: a balance in one currency, for example Alice holds EUR 100.00.
- **Ledger**: the list of every money movement ever made. It is **append-only**: a mistake is corrected by
  a new entry, never by editing an old one, so the history can always be audited.
- **Ledger entry**: one line of that list. It records which account, how much, when, and a reference to
  the transfer it belongs to. Money going out is **negative** (a debit); money coming in is **positive**
  (a credit).
- **Double entry**: every transfer writes at least two entries that add up to zero (−10.00 and +10.00).
  Money therefore only ever moves; it is never created or destroyed.
- **Invariant**: a rule that must be true at every moment. The big one here is *the sum of all balances
  never changes*.

### 1.2 Money: why not `double`

A `double` stores numbers in binary and cannot hold 0.10 exactly: `0.1 + 0.2` gives `0.30000000000000004`.
Over millions of postings the error grows into real cents. [`Money`](src/main/java/com/example/ledger/model/Money.java)
uses `BigDecimal`, which stores the digits exactly (an integer plus a "scale", the number of decimals).
Its constructor enforces every rule, so an invalid `Money` cannot exist anywhere in the program:

- **No more decimals than the currency allows** (ISO 4217 minor units: EUR 2, JPY 0, BHD 3). `EUR 10.001`
  is refused, not rounded, because silent rounding hides bugs upstream.
- **The scale is normalised**: `EUR 2.5` becomes `EUR 2.50`. This matters because `BigDecimal.equals`
  treats 2.5 and 2.50 as *different*; after normalising, the record's `equals` is safe.
- **At most 18 digits in total.** That covers any realistic amount and fits in a `long` counted in minor
  units (cents for EUR). It also blocks hostile text like `"1E+1000000000"` (13 characters meaning a 1
  followed by a billion zeros).
- **There is no factory that takes a `double`.** `new BigDecimal(0.1)` would copy the binary error
  (0.1000000000000000055511151231257827021181583404541015625). Use text: `Money.of("0.10", "EUR")`.

Rounding happens in exactly one place, on purpose: `Money.multiply`, used for percentage fees, rounds
**once** with **HALF_EVEN**. 0.5 % of EUR 5.00 is 0.025, which becomes 0.02 (HALF_EVEN goes to the
even neighbour); HALF_UP would give 0.03. Over many payments HALF_EVEN's ups and downs cancel out.

### 1.3 One transfer, step by step

Alice (`100000000001`) has EUR 100.00 and Bob (`100000000002`) has 0.00. The fee is a flat EUR 0.50, paid
into the fee account `900000000000`. We call `transfer(Alice, Bob, EUR 10.00, "k-1")`. The code is in
[`TransferService`](src/main/java/com/example/ledger/service/TransferService.java):

1. **Correlation id.** A random UUID goes into the MDC (section 1.7), so every log line of this call can
   be found with one search.
2. **Validate.** Both accounts and the amount must be present, the key must match
   `[A-Za-z0-9._:-]{1,64}`, the amount must be positive, and the two accounts must differ. Otherwise:
   `InvalidTransferException`.
3. **Idempotency.** [`IdempotencyStore`](src/main/java/com/example/ledger/service/IdempotencyStore.java)
   checks the key. If "k-1" already moved money for the same request, the first result comes back and
   nothing moves (section 1.6).
4. **Fee.** `FeeCalculator.feeFor(EUR 10.00)` returns EUR 0.50. It is a pure calculation, so it runs
   before any lock is taken.
5. **Load and check currencies** of both accounts. A missing account gives `AccountNotFoundException`, and
   a different currency gives `CurrencyMismatchException`. An account's currency never changes, so this
   needs no lock.
6. **Lock** every account whose balance will change: Alice, Bob and the fee account, in ascending id
   order (section 1.5).
7. **Phase 1, compute (may fail).** A transfer id is created, `T00000001`, and then four entries:

   | Entry | Account | Amount | Reference |
   |---|---|---|---|
   | T00000001-1 | Alice ****0001 | −10.00 | T00000001 |
   | T00000001-2 | Bob ****0002 | +10.00 | T00000001 |
   | T00000001-3 | Alice ****0001 | −0.50 | T00000001/FEE |
   | T00000001-4 | fee account ****0000 | +0.50 | T00000001/FEE |

   Each account's net change comes from the entries: Alice −10.50, Bob +10.00, fees +0.50, which add up to
   0. Alice is re-read under the lock and `Account.debit(10.50)` runs. If she held less, it would throw
   `InsufficientFundsException` ("has EUR … but needs EUR 10.50"). **Nothing has been saved yet.**
8. **Phase 2, commit (cannot fail).** Save the three new balances and append the four entries.
9. **Unlock** in reverse order, in a `finally` block, so the locks are released even after an exception.
10. **Log** one INFO line, `transfer POSTED transferId=T00000001 key=k-1 from=****0001 to=****0002
    amount=EUR 10.00 fee=EUR 0.50`, and remove the correlation id.

Result: Alice 89.50, Bob 10.00, fee account 0.50. The total is still 100.00.

Why is it all-or-nothing? Everything that can fail happens in phase 1, before anything is written. The
test `aCreditThatWouldPassEighteenDigitsChangesNothingAtAll` proves it. Alice's debit was already
computed when Bob's credit failed the 18-digit rule, and neither was saved.

### 1.4 What can go wrong, and what happens

| Situation | The caller gets | Money moved? | Log line |
|---|---|---|---|
| amount 0 or negative, same account twice, bad key, missing argument | `InvalidTransferException` (INVALID_TRANSFER) | no | INFO `REJECTED` |
| an account does not exist | `AccountNotFoundException` (ACCOUNT_NOT_FOUND) | no | INFO `REJECTED` |
| the amount's currency differs from an account's | `CurrencyMismatchException` (CURRENCY_MISMATCH) | no | INFO `REJECTED` |
| balance below amount + fee | `InsufficientFundsException` (INSUFFICIENT_FUNDS), with available and required | no | INFO `REJECTED` |
| the same key and the same details again | the first `TransferResult` (the same object) | no, it moved once already | INFO `REPLAYED` |
| the same key with different details | `IdempotencyKeyConflictException` (IDEMPOTENCY_KEY_CONFLICT) | no | INFO `REJECTED` |
| a bug, such as a fee calculator returning a negative fee or another currency | `IllegalStateException` | no | ERROR `FAILED` + stack trace |
| a credit that would pass 18 digits | `IllegalArgumentException` | no | ERROR `FAILED` |

A business refusal is a normal outcome, so it is logged at INFO. An ERROR means "a developer must look at
this". Mixing them up makes on-call alerts useless.

### 1.5 Two threads at once: why locks, and why the order matters

**Without locks, money appears out of nowhere.** Alice has 100.00. Thread 1 sends 60 to Bob while thread 2
sends 60 to Carol:

1. Both threads read Alice = 100.00.
2. Both check that 100 ≥ 60.
3. Both save Alice = 40.00.
4. Bob and Carol each gain 60.

Alice paid 60 once, yet 120 left her account. This is a **lost update**. The mutation check measured
exactly this: with the locks removed, the 10,000-transfer run ended with totals between EUR 493,844.55
and EUR 560,802.07 instead of EUR 500,000.00, in 12 of 12 trials. Money was destroyed as well as created,
because two credits to one account can also overwrite each other.

**With locks taken in any order, threads deadlock.**

1. Thread 1 sends Alice → Bob: it locks Alice and waits for Bob.
2. Thread 2 sends Bob → Alice: it locks Bob and waits for Alice.
3. Each waits for the other for ever.

**The fix: one global order.** [`AccountLocks`](src/main/java/com/example/ledger/service/AccountLocks.java)
puts the ids in a `TreeSet`, so every thread locks the lower id first. Thread 2 must now lock Alice before
Bob. It can never hold Bob while waiting for Alice, so there is no cycle and no deadlock. The mutation
check broke this rule (locks in caller order) and got a detected deadlock in 12 of 12 trials.

The same rule binds **every** code path that takes several locks. The
[`LedgerAuditor`](src/main/java/com/example/ledger/service/LedgerAuditor.java) locks all 51 accounts to
total them, in the same order. In the broken version, the auditor was one of the deadlocked threads in
11 of the 12 trials.

Why the auditor needs locks at all: phase 2 saves balances one at a time. An unlocked reader could see
Alice already debited but Bob not yet credited, and report money that seems to have vanished for a
microsecond.

### 1.6 Retries: idempotency

A client sends a transfer and the network times out. Did the money move? The client cannot know, so it
sends the request again **with the same idempotency key**. The store keeps, for each key, the request and
a `CompletableFuture` holding its result:

| Case | What happens |
|---|---|
| retry after a success | `putIfAbsent` finds the key, the requests are equal, and the first result comes back. Nothing moves; the log says `REPLAYED … originalCorrId=…` |
| duplicate **while the first is still running** | the duplicate waits on the first attempt's future (`join()`), then returns the same result. 200 rounds of 8 threads released at once by a `CyclicBarrier`: exactly 1 transfer per key |
| the first attempt **fails** (e.g. not enough money) | the key is removed first, then any waiting duplicates receive the same exception. A later retry (after a top-up) runs afresh |
| the same key with **different details** | `IdempotencyKeyConflictException`: almost always a client bug, so it is refused loudly |

`putIfAbsent` on a `ConcurrentHashMap` is atomic: when two threads race for a new key, exactly one wins.
The trickiest path (a duplicate waiting for a first attempt that then fails) has its own deterministic test,
`IdempotencyStoreTest`. Latches hold the first attempt open until the duplicate is provably waiting.

### 1.7 Logs a support engineer can use

- **One line per call**: `POSTED`, `REPLAYED` or `REJECTED` at INFO, `FAILED` at ERROR with the stack trace.
  Each run of the simulation wrote exactly 10,000 lines for 10,000 requests.
- **Correlation id.** The **MDC** (Mapped Diagnostic Context) is a per-thread map that Logback prints in
  every line (`%X{corrId}`). A search for one id returns everything that request did. Pool threads are
  reused, so the id is removed in `finally`; otherwise it would leak into the next request. If the caller
  already set an id (a web filter, say), the service uses it and leaves it alone: **whoever puts it in,
  takes it out**.
- **Masking.** `AccountId.toString()` returns `****0042`. Logs, exception messages and other records' `toString`
  are therefore safe *by default*, and code must call `.value()` to get the full number. Measured: 0 full
  account numbers in 100,000 log lines.
- **Log injection.** A key containing a line break could forge a fake log line. Keys are restricted to
  `[A-Za-z0-9._:-]`, and an invalid key is logged as `<invalid>`. Account ids allow letters and digits only,
  and the error for a bad id never echoes it.
- **Log after unlocking.** Writing to a file is slow I/O and must not stretch the time locks are held.
  As a result, lines can appear out of id order (T00000008 before T00000002). Use the transfer id and the
  timestamp, not the line order.

### 1.8 The experiment and how it proves the claims

[`TransferSimulation`](src/main/java/com/example/ledger/sim/TransferSimulation.java) does the following:

- It creates 50 accounts of EUR 10,000.00 and a fee account.
- It generates 10,000 requests from seed 42. Payer and payee are random and never the same; amounts run
  from EUR 0.01 to 2,000.00 in whole cents.
- It starts 8 worker threads behind one start latch, so they all begin together. Worker *w* handles
  requests *w*, *w* + 8, *w* + 16, …
- While the workers run:
  - an **auditor** thread keeps taking consistent totals;
  - the main thread asks the JVM for **deadlocked threads**, straight away and then every 100 ms.

[`ConcurrencyTest`](src/test/java/com/example/ledger/sim/ConcurrencyTest.java) then makes six checks, for
each of the four fee modes:

1. **No deadlock**: `run()` returned, and the JVM reports no stuck `sim-` threads.
2. **Every request accounted for**: posted + refused for funds = 10,000; nothing else went wrong.
3. **Total unchanged** at the start, at the end, and in every mid-run snapshot.
4. **Re-check from raw data**: summing the balances directly gives EUR 500,000.00, and no balance is negative.
5. **Reconciliation**: for every account, its opening balance plus its ledger entries equals its balance now.
6. **Double entry**: each posting's entries sum to zero, and the number of entries matches.

Two more pieces make this evidence rather than hope:

- **Negative control.** [`DeadlockWatchdogTest`](src/test/java/com/example/ledger/sim/DeadlockWatchdogTest.java)
  builds a real deadlock (two threads, two locks, opposite order) and checks that the watchdog names both
  threads. A detector you have never seen fire proves nothing.
- **Mutation check.** [`scripts/mutation-check.ps1`](scripts/mutation-check.ps1) breaks the locking on
  purpose. With caller-order locks, 12 of 12 trials deadlocked; with no locks, 12 of 12 gave wrong totals.
  The tests fail when the design is broken.

The mutation check also found a real flaw in the first version of the harness. Threads deadlocked by one
run never end, and every run used the same thread names, so later runs in the same JVM reported the old
deadlock as their own. Each run now has its own names (`sim-1-…`, `sim-2-…`), and a regression test plants
stale deadlocked threads to prove a new run ignores them.

### 1.9 Suggested reading order for the code

1. `model/Money` → `AccountId` → `Account` → `LedgerEntry`
2. `fee/FeeCalculator` → `FlatFee` → `PercentageFee` → `TieredFee`
3. `exception/` (short)
4. `store/` (interfaces first)
5. `service/AccountLocks` → `IdempotencyStore` → `TransferService` → `LedgerAuditor`
6. `sim/TransferSimulation` → `DeadlockWatchdog` → `SimulationApp`
7. Tests: `TransferServiceTest`, `IdempotencyTest`, `TransferLoggingTest`, `ConcurrencyTest`, `DeadlockWatchdogTest`

---

## 2. Decisions and why

### Money and the model

| Decision | Why | Not chosen |
|---|---|---|
| `BigDecimal` amount + `java.util.Currency`, as a record | exact decimals; a value object with `equals`/`hashCode` for free | `double` (binary error); `long` cents (works, but the scale per currency then lives in every caller's head) |
| Refuse extra decimals (`EUR 10.001`, even `10.500`) | silent rounding hides upstream bugs; `setScale(…, UNNECESSARY)` makes the machine check "no rounding" | rounding on input, or stripping trailing zeros |
| Normalise the scale to the currency's minor units | `BigDecimal.equals(2.5, 2.50)` is false; after normalising, record equality is safe | comparing with `compareTo` everywhere (easy to forget once) |
| At most 18 digits; parse at most 40 characters | fits a `long` in minor units; blocks billion-digit exponents and slow parsing | no limit |
| Currency codes upper-case only; XAU, XXX (no minor unit) refused | ISO 4217 codes are upper-case; gold is not cash | lower-casing the input |
| Signed entry amounts (debit negative) | a posting sums to zero, which makes checks one-liners | separate debit/credit columns |
| `AccountId`: 1–34 upper-case letters or digits; masked `toString` | 34 is the longest IBAN; masking by default beats remembering to mask | masking at each log call |
| The error for a bad account id does not echo the input | the input may be a real account number in the wrong format | echoing it for convenience |
| No overdraft: `Account` refuses a negative balance | the simplest safe rule for a first version | credit limits |

### Transfers

| Decision | Why | Not chosen |
|---|---|---|
| Check order: arguments → key → idempotency → fee → accounts and currencies → locks → funds | cheap checks first; the currency mismatch is reported before insufficient funds and needs no lock | locking first |
| Lock every account whose balance changes (2, or 3 with a fee) | the fee account's balance changes too, so it needs the same protection | locking only from/to |
| Phase 1 computes everything, phase 2 only writes | all-or-nothing without a database: phase 2 cannot fail | write as you go, then try to undo |
| New balances derived from the entries' net change | balances and ledger can never disagree; handles the fee account paying itself | updating balances separately from entries |
| Transfer ids from an `AtomicLong` (`T%08d`), gaps allowed | unique and ordered, cheap; a refused transfer still uses a number, like database sequences | UUIDs (fine, but hard to read in a demo) |
| `Clock` injected | tests fix the time (`2026-12-09T10:15:30Z`) | `Instant.now()` |
| The fee account must exist when the service starts | misconfiguration fails at start-up, not on the first payment | lazy checks |
| A broken fee (negative, wrong currency) is an `IllegalStateException` | it is a bug, not a customer error: ERROR log with a stack trace | treating it as a refusal |

### Concurrency

| Decision | Why | Not chosen |
|---|---|---|
| One `ReentrantLock` per account | the number of locks varies (2, 3, or 51 for an audit), which nested `synchronized` cannot express | one global lock (correct but serialises everything) |
| Ascending `AccountId` order via `TreeSet` | breaks circular wait; also drops duplicates | `tryLock` with timeout and retry (more code, livelock risk) |
| Non-fair locks | faster under contention; critical sections last microseconds | fair locks |
| Unlock in reverse order in `finally` | locks are always released, even after an exception | unlocking on the happy path only |
| `ConcurrentHashMap` stores, `ConcurrentLinkedQueue` ledger | thread-safe without a global lock | `synchronized` collections |
| The auditor uses the same locks and order | consistent totals, no deadlock with transfers | reading balances without locks (false alarms) |

### Idempotency

| Decision | Why | Not chosen |
|---|---|---|
| `ConcurrentHashMap.putIfAbsent` + `CompletableFuture` | one winner per key; duplicates wait for the winner's result | `synchronized` on the whole store |
| Remember successes only; a failure frees the key | nothing moved, so after a top-up the same key may succeed | replaying the error too (also valid if documented) |
| Same key, different details → conflict | a reused key is almost always a client bug | silently returning the old result |
| No expiry, in memory | enough for one process; listed as a limitation | a TTL (a good exercise, see section 5) |

### Fees

| Decision | Why | Not chosen |
|---|---|---|
| `FeeCalculator` interface (strategy) with `NONE` | the service does not care how a fee is priced; new tariffs need no service change | `if/else` on a fee type |
| `TieredFee` holds other calculators (composite) | bands can be flat, percentage, or even tiered | one class with every option |
| HALF_EVEN, rounding once | no upward drift; one defined rounding point | HALF_UP; rounding intermediate results |
| A fee is its own pair of entries (`T…/FEE`) | statements show the fee separately; fee revenue is easy to report and reverse | adding the fee to the transfer entry |
| A zero fee writes no entries and takes no fee lock | a zero-amount entry is meaningless; one lock fewer | always 4 entries |
| The sender pays on top of the amount | the common retail rule | the receiver pays (deducted) |

### Logging

| Decision | Why | Not chosen |
|---|---|---|
| SLF4J API; Logback at `runtime` scope | the code depends on the facade only, so the implementation can be swapped | calling Logback directly |
| One line per call, INFO for outcomes, ERROR for bugs | easy counting and alerting | a line per step |
| `corrId` = random UUID in the MDC; the owner removes it | traceable requests; no leaks between pooled requests | passing the id through every method |
| Log after unlocking | I/O must not extend lock time | logging inside the critical section |
| Transfer log at `logs/transfers.log`, rewritten each run; console WARN and above only | the simulation prints its own report; each run's log stands alone | appending for ever |
| The logging setup lives in `config/logback.xml`, outside the jar | a library that ships `logback.xml` imposes its logging on every application that uses it; Project 2 found this when it started using this jar | keeping it in `src/main/resources` |
| The service logger is OFF in tests; `TransferLoggingTest` captures it | quiet, fast tests that still verify the real log output | asserting by eye |

### Simulation, measurement and tooling (minor defaults picked for you)

- **Workload:**
  - 50 accounts × EUR 10,000.00, 8 threads, 10,000 transfers, seed 42, tiered fees by default (the spec's
    numbers plus a balance large enough that most transfers succeed).
  - Amounts EUR 0.01–2,000.00 in whole cents, uniform; payer and payee uniform and never the same.
- **Fee schedules (made up for the demo):** tiered is up to 100.00: 0.10; up to 1,000.00: 0.2 %; above:
  2.50. Flat is 0.50; percentage is 0.2 %.
- **Account numbers:** customers `1` + 11 digits (`100000000001`…), fee account `900000000000`. Fixed width,
  so text order equals numeric order (easier to read; not needed for correctness).
- **Threads:**
  - Workers are daemon threads behind a start latch: maximum contention, and a stuck thread cannot keep
    the JVM alive.
  - The auditor pauses 1 ms between snapshots.
  - The watchdog checks straight away, then every 100 ms. The time limit is 30 s.
  - Thread names `sim-<run>-…`.
- **Measurement:**
  - "requests/s" counts refused requests too, because each went through the service.
  - `scripts/measure.ps1` runs 5 times per mode, each in a fresh JVM, and reports median, fastest and
    slowest.
  - `scripts/mutation-check.ps1` runs 3 rounds × 4 fee modes per mutant. It restores the source from
    memory, never with `git checkout`, so your uncommitted edits are safe.
- **Build:**
  - Maven with `maven.compiler.release=21` and `-Xlint:all,-serial` (every warning except serialization,
    which we never use).
  - The JUnit BOM pins module versions. JaCoCo fails the build below 90 % line coverage.
  - Exit codes 0 (held), 1 (broken or failed) and 2 (bad arguments) let a script or CI job react. Found
    in the final check: on Windows, `mvn.cmd` reports every non-zero code as 1, so the 2 only shows when
    the class is started with `java` directly.
- **Repository:**
  - One repository at the `BeforeJoin` root, one folder per project; package `com.example.ledger` (no real
    company name).
  - No `.env`: this project has no secrets. `.gitattributes` keeps sources LF and Windows scripts CRLF.

---

## 3. Glossary

- **Append-only**: data is only ever added, never changed or deleted. Ledgers work this way so that history
  can be audited.
- **AssertJ**: a library of fluent test assertions, e.g. `assertThat(balance).isEqualTo(eur("89.50"))`.
- **Atomicity**: all of an operation happens, or none of it does.
- **Auditor / consistent snapshot**: a reading of all balances taken while holding all their locks, so no
  transfer is half-visible.
- **BigDecimal**: an exact decimal number: an unscaled integer plus a *scale* (digits after the point).
  *Precision* is the total number of significant digits.
- **BOM (bill of materials)**: a Maven POM that pins the versions of a family of libraries together.
- **Branch coverage**: the share of `if`/`else` outcomes the tests executed. **Line coverage** is the
  share of lines executed. Neither proves correctness; they show what was never run.
- **Coffman conditions**: the four conditions that must *all* hold for a deadlock: mutual exclusion,
  hold-and-wait, no preemption, circular wait. Break any one and deadlock is impossible.
- **Compact constructor**: a record constructor without a parameter list, used to validate or normalise
  fields.
- **CompletableFuture**: a box for a result that may not exist yet. Other threads can wait on it with
  `join()`.
- **Composite pattern**: building a bigger object from smaller ones that share its interface (`TieredFee`
  is made of `FeeCalculator`s).
- **ConcurrentHashMap**: a thread-safe map. Single operations like `putIfAbsent` and `computeIfAbsent` are
  atomic; a sequence of operations is not.
- **ConcurrentLinkedQueue**: a thread-safe queue that needs no locks (a lock-free algorithm).
- **Contention / hot spot**: many threads wanting the same lock at once, so they queue. Here, the fee
  account.
- **Correlation id**: an id attached to every log line of one request, so the whole request can be found
  with one search.
- **CountDownLatch**: a one-time gate. Threads wait until a counter reaches zero (our "start gun").
- **Critical section**: code that only one thread at a time may run, i.e. the code inside the locks.
- **CyclicBarrier**: a reusable gate that opens when N threads have arrived. Used to fire 8 duplicates at
  the same instant.
- **Daemon thread**: a thread that does not keep the JVM running. If only daemon threads remain, the JVM
  exits.
- **Deadlock**: threads each holding a lock the other needs, all waiting for ever.
- **Defensive copy**: copying a mutable input (`List.copyOf`) so the caller cannot change our data
  afterwards.
- **Dependency inversion**: high-level code (the service) depends on interfaces (repositories), not on
  concrete classes. The implementation is plugged in from outside.
- **Double-entry bookkeeping**: every movement is recorded as entries that sum to zero.
- **Exit code**: the number a program returns to the shell or CI. 0 means success.
- **Facade (SLF4J)**: SLF4J is only an API. Logback, behind it, does the writing.
- **Fair / non-fair lock**: a fair lock serves waiting threads first-come-first-served; a non-fair lock lets
  a newcomer jump the queue, which is faster.
- **Flaky test**: a test that sometimes passes and sometimes fails with no code change, usually because of
  timing.
- **Functional interface**: an interface with one abstract method, so a lambda can implement it
  (`amount -> fee`).
- **HALF_EVEN (banker's rounding)**: ties go to the even neighbour (0.025 → 0.02, 0.035 → 0.04).
- **ISO 4217 / minor units**: the standard list of currency codes and how many decimals each uses.
- **Idempotency / idempotency key**: doing something twice has the same effect as doing it once; the key
  identifies "the same request".
- **Immutability**: an object that never changes after construction, and is therefore automatically
  thread-safe.
- **Invariant**: a rule that must hold at all times (the total money never changes).
- **JaCoCo**: the Java code-coverage tool used here. A Java agent records which lines the tests executed.
- **JIT warm-up / cold JVM**: the JVM compiles hot code to machine code while it runs, so a fresh JVM is
  slower at first.
- **JUnit 5 annotations**: the test framework. `@Test`, `@ParameterizedTest` (one test, many inputs),
  `@Nested` (grouping), `@Timeout`.
- **Ledger / ledger entry**: the record of all money movements, and one line of it.
- **Livelock**: threads that keep reacting to each other (for example retrying) without making progress.
- **Lock ordering**: always acquiring locks in one global order. It prevents circular wait.
- **Log injection**: putting a line break or fake text into logged input to forge log lines.
- **LongAdder**: a counter built for many threads incrementing at once, faster than `AtomicLong` under
  contention.
- **Lost update**: two threads read the same value and both write, so one write is lost.
- **Masking**: hiding all but the last few characters of sensitive data (`****0042`).
- **MDC (Mapped Diagnostic Context)**: a per-thread map that the logger adds to every line.
- **Median**: the middle value of a sorted list, less disturbed by one slow run than the average.
- **Mutation testing**: breaking the code on purpose to check that the tests notice.
- **Mutual exclusion**: at most one thread holds a given lock.
- **Negative control**: a test that deliberately produces the failure, to prove the detector can see it.
- **Race condition**: a result that depends on the timing of threads.
- **Reconciliation**: checking that two records agree (opening balance + entries = current balance).
- **Record**: a Java class for immutable data. Fields, constructor, `equals`, `hashCode` and `toString`
  are generated.
- **ReentrantLock**: an explicit lock object (`lock()`/`unlock()`). "Reentrant" means the thread holding it
  may lock it again.
- **Repository**: an interface that hides how objects are stored (memory now, a database later).
- **Seed**: the starting value of a pseudo-random generator. The same seed gives the same numbers.
- **Strategy pattern**: a family of interchangeable algorithms behind one interface (`FeeCalculator`).
- **Surefire**: the Maven plugin that runs the tests.
- **ThreadLocal**: a variable with a separate value per thread. The MDC is built on it.
- **ThreadMXBean**: a JVM management interface. `findDeadlockedThreads()` lists threads in a deadlock.
- **Throughput**: work done per unit of time (requests per second).
- **Two-phase posting**: compute everything that can fail first, then write with operations that cannot
  fail.
- **Value object**: an object defined only by its values (two `EUR 10.00` are interchangeable).
- **Watchdog**: a check that watches a running system for a failure, here deadlock.

---

## 4. Ten interview questions with model answers

**1. Why `BigDecimal` for money, and what are its traps?**
A `double` is binary floating point, and 0.1 has no exact binary form, so errors creep in and add up over
millions of postings. `BigDecimal` stores the decimal digits exactly. It has two traps. First,
`new BigDecimal(0.1)` copies the double's binary error; use the `String` constructor or
`BigDecimal.valueOf`, and my `Money` has no `double` factory at all. Second, `equals` compares the scale
too, so 2.5 ≠ 2.50. My `Money` normalises the scale to the currency's minor units in its constructor,
which makes record equality safe.

**2. How do you handle decimals and rounding?**
On input I don't round: `EUR 10.001` is refused, because silently rounding hides an upstream bug. The
constructor uses `setScale(minorUnits, UNNECESSARY)`, which throws if rounding would be needed, so "no
rounding" is enforced by the machine. Rounding happens in one place: percentage fees, once, at the end,
with HALF_EVEN. That way the ups and downs cancel and two systems computing the same fee agree. I also cap
amounts at 18 digits, which fits a `long` in minor units and blocks hostile input like `1E+1000000000`.

**3. How is a transfer atomic without a database?**
There are two layers. First, mutual exclusion: I lock every account whose balance changes (from, to, and
the fee account when there is a fee) for the whole read-check-write. Second, compute-then-commit: inside
the locks, phase 1 builds the entries and computes every new balance, and that is where
`InsufficientFundsException` or an overflow can be thrown. Phase 2 only saves, with operations that cannot
fail. So either everything is written or nothing is. A test proves it: when Bob's credit overflows, Alice's
already-computed debit is not saved. With a database, one transaction gives the same guarantee.

**4. How do you prevent deadlock?**
A deadlock needs all four Coffman conditions; I break circular wait. Every code path that takes several
account locks takes them in ascending account-id order: the service and also the auditor that locks all
51. A cycle would need a thread holding a higher id while waiting for a lower one, which the order forbids.
I have evidence in three forms. A test fires 2 × 100,000 opposite-order requests. The simulation asks the
JVM's `ThreadMXBean` for deadlocked threads while it runs. A mutation check that removes the ordering
deadlocks in 12 of 12 trials. The alternative is `tryLock` with a timeout and retry, but that adds retry
logic and a livelock risk.

**5. What is idempotency, and how does yours handle concurrent duplicates and failures?**
Doing it twice has the same effect as doing it once. Clients retry after timeouts with the same key. My
store maps key → (request, `CompletableFuture` of the result). `putIfAbsent` is atomic, so one thread
wins and posts. A concurrent duplicate finds the winner's entry and waits on its future, so it returns the
same result and the money moves once. I tested 200 rounds of 8 threads released by a barrier: exactly 1
transfer per key. If the first attempt fails, I remove the key *before* waking the waiters with the same
exception, so a retry after a top-up works. The same key with different details is refused as a client
bug. In production this becomes a database table with a unique constraint on the key, plus expiry.

**6. How do you know your concurrency test would catch a bug?**
I did three things.
- **I check during the run, not just at the end.** An auditor took 426 consistent snapshots across 10
  runs, with 0 differences.
- **I re-derive from raw data.** I reconcile every account (opening + entries = balance) and check that
  every posting nets to zero.
- **I proved the checks fail when they should.** A negative-control test builds a real deadlock and the
  watchdog names both threads. A mutation check that breaks the lock ordering deadlocks in 12 of 12
  trials; one that removes the locks breaks the total in 12 of 12, with totals from EUR 493,844.55 to
  560,802.07.

That mutation check even found a bug in my harness: a stale deadlock from one run was blamed on the next
run. I fixed it with per-run thread names and a regression test. I'm careful with the claim, though. A
passing test shows the bug didn't happen in those interleavings. The correctness argument is the lock
ordering.

**7. Why a `FeeCalculator` interface, and why post fees as separate entries?**
It is the strategy pattern. The service asks "what is the fee for this amount?" and doesn't care whether
it's flat, percentage or tiered, so a new tariff needs no change to the transfer code. `TieredFee` is also
a composite: each band delegates to another calculator. Fees get their own pair of ledger entries, with
reference `T…/FEE`, because a statement must show the fee separately. Fee income must also be reportable,
and a fee may be refunded without touching the transfer. The payer's balance must cover amount + fee, and
a fee that rounds to zero writes no entries.

**8. How do you trace a request in the logs without exposing account numbers?**
Each call writes exactly one line, with a correlation id that I put in the MDC. The MDC is a per-thread
map printed on every line, and I remove the id in `finally` because pool threads are reused. Masking is
built into the type: `AccountId.toString()` returns `****0042`, so log lines, exception messages and
`toString` of other records are safe by default. I also block log injection: idempotency keys allow a safe
character set only, invalid ones are logged as `<invalid>`, and bad account ids are never echoed. Tests
capture the real log events. Across 100,000 logged requests there were 0 full account numbers.

**9. Your fee account is a hot spot. What would you do at scale?**
Every fee-charging transfer locks the same account, so those transfers queue on it. With tiered fees my
median run took 21 % longer than without fees, although that also includes the fee work itself, so I
would first measure the lock contention alone. Options:
- shard the fee account into N sub-accounts chosen by a hash of the payer, and sum them for reporting;
- record fees as insert-only entries and compute the fee balance by aggregation, or sweep accrued fees
  in batches;
- in a database, update the row with a short atomic `balance = balance + ?`.

Whatever I change, I'd measure it before and after with the same script.

**10. What changes when this runs on several servers with a database?**
JVM locks don't span processes, so the database becomes the source of truth. One transaction per
transfer: lock both rows with `SELECT … FOR UPDATE` in ascending id order (the same ordering rule, so
fewer deadlocks; PostgreSQL would detect one and abort a transaction anyway). Alternatively, use
optimistic locking with a version column and retry. The idempotency key goes into a table with a unique
constraint in the same transaction, so a concurrent duplicate fails fast and reads the stored result. The
ledger entries are inserted in that transaction too. Events go out through a transactional outbox, so a
crash can't publish a transfer that didn't commit. I'd rerun the same concurrency test against it with
Testcontainers.

---

## 5. Three modifications to try later

1. **Expose it over REST with Spring Boot** (the spec's stretch goal).
   - Add `POST /transfers` with an `Idempotency-Key` header.
   - Map each `ErrorCode` to an HTTP status: 400 invalid, 404 not found, 409 key conflict, and 422 for
     currency mismatch and insufficient funds. Return error bodies as `application/problem+json`.
   - Add a servlet filter that copies an `X-Correlation-Id` header into the MDC. The service's
     owner-rule already supports a caller-set id.
   - Test with MockMvc.
   - *Measure:* requests/s over HTTP compared with the in-process numbers.
2. **Persist to PostgreSQL** with Testcontainers.
   - Create tables `account(id, currency, balance, version)`, `ledger_entry` (insert-only) and
     `idempotency_key(key UNIQUE, request_hash, result)`.
   - Implement `AccountRepository` and `LedgerRepository` with JDBC.
   - Replace `AccountLocks` with `SELECT … FOR UPDATE ORDER BY id`.
   - Run the same `ConcurrencyTest` against the database.
   - *Expect:* the invariant still holds, and throughput is much lower. *Measure* by how much.
3. **Remove the fee-account hot spot.**
   - Split the fee account into 8 sub-accounts, chosen by `Math.floorMod(payer.hashCode(), 8)`. Plain `%`
     can return a negative number for a negative hash code. `feesCollected` becomes their sum.
   - Rerun `scripts/measure.ps1` and see whether the 21 % median gap between tiered and no fees shrinks.
   - Rerun `scripts/mutation-check.ps1`: it must still catch both bugs.
   - *Hypothesis to test:* most of the gap is contention, not the extra entries.

---

## 6. Resume bullets (measured numbers only)

- Built a framework-free Java 21 ledger core with immutable BigDecimal money, double-entry postings,
  idempotent transfers and flat/percentage/tiered fee strategies. Covered by 171 JUnit 5 + AssertJ tests
  at 96.5 % line coverage (JaCoCo).
- Verified thread safety under load: 10,000 random transfers on 8 threads across 50 accounts kept the
  EUR 500,000 total unchanged in 10 of 10 runs, with 426 live audit snapshots, 0 differences and
  0 deadlocks. Used account-ordered `ReentrantLock` locking; median run 366 ms with fees.
- Proved the tests catch real concurrency bugs with a mutation check: removing lock ordering deadlocked
  12 of 12 trials and removing locks broke the money total in 12 of 12. Structured SLF4J/MDC logging
  with masked account numbers: 0 leaks across 100,000 logged requests.

### Numbers to remember

| What | Value |
|---|---|
| Tests / line coverage / branch coverage | 171 / 96.5 % (530 of 549) / 90.7 % (165 of 182) |
| Concurrency run | 10,000 transfers, 8 threads, 50 accounts, EUR 500,000.00 total |
| Median elapsed, tiered fees / no fees | 366.2 ms / 302.7 ms (5 runs each, fresh JVM) |
| Invariant held / mid-run snapshots / differences | 10 of 10 runs / 426 / 0 |
| Mutation check | caller-order locks: deadlock 12 of 12; no locks: wrong total 12 of 12 |
| Logs | 10,000 lines per run, 0 without a correlation id, 0 full account numbers in 100,000 |
| Duplicate-key race | 200 rounds × 8 threads → exactly 1 transfer per key |
