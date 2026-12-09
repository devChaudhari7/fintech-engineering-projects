# Study guide · p02 payments API

How to use this guide. Section 1 explains the system in plain language, in the order a payment travels
through it; read it with the code open. Section 2 gives the reason behind each decision, for the moment
someone asks "why did you do it this way?". Section 3 is a glossary of every concept used. Sections 4 to 6
are interview practice, three changes to try on your own, and resume bullets built only from measured
numbers.

## 1. Walkthrough in plain language

### 1.1 The words

- **Payment instruction**: "move EUR 125.50 from Alice's account to Bob's account on this date". Banks
  exchange these as ISO 20022 messages; the customer credit transfer between banks is called **pacs.008**.
  Our JSON keeps its core fields: the **debtor** (who pays: name, IBAN, BIC), the **creditor** (who
  receives), the instructed amount and currency, the **remittance information** (the text the creditor
  sees, such as an invoice number) and the requested execution date.
- **IBAN**: the international account number: a country code (FR), two check digits (76), then the
  national account number. **BIC**: the bank's own identifier, the "SWIFT code" (LEDGFRPPXXX).
- **Execution date**: the business day on which the money moves. **Cut-off**: the time after which a
  payment received today moves to the next business day (16:00, Paris time, here). **Business day**: not a
  Saturday or Sunday, and not a TARGET2 holiday (1 January, Good Friday, Easter Monday, 1 May, 25 and 26
  December).
- **Booking**: writing the payment into the ledger. The debtor's account is debited and the creditor's
  account (or, for another bank, our clearing account for that currency) is credited: two ledger entries
  that always add up to zero.
- **Core banking**: the bank's system of record for accounts. This service asks it one question: is the
  debtor's account open, blocked, closed, or not held here?
- **Statuses**: RECEIVED (stored, not checked yet), VALIDATED (core banking said yes; waits for its date or
  for a busy account), BOOKED (the money moved), REJECTED (refused, with an ISO 20022 reason code).
- **Idempotency key**: a unique string the client sends in the `Idempotency-Key` header. Sending the same
  request twice with the same key must never pay twice.

### 1.2 One payment, step by step

Follow `POST /payments` through the code:

1. **`api/CorrelationIdFilter`** takes the caller's `X-Correlation-Id` if it is safe (letters, digits,
   `.`, `_`, `-`, at most 64), otherwise makes a new UUID. It puts it in the MDC, so every log line of this
   request carries it, and returns it in the response header.
2. **Spring Security** (`config/SecurityConfig`) checks the bearer token. No valid token: 401. A token
   without the scope `payments:write`: 403. Both answers are problem details (section 1.5).
3. **`api/PaymentController`**. Jackson reads the JSON strictly: an unknown field, a duplicate key or a
   number where text is expected is a 400. Bean Validation then checks each field (`@ValidIban`,
   `@ValidBic`, lengths, no control characters) and the request as a whole (`@PaymentRules`: supported
   currency, amount above zero with the right number of decimals, dates). Every mistake is reported in one
   answer, each with a JSON pointer such as `#/debtor/iban`.
4. **`processing/PaymentService.submit`** computes the request's fingerprint and runs **T1**, one
   transaction: INSERT the key into `idempotency_record`, INSERT the payment as RECEIVED, INSERT its
   `PaymentCreated` event into `outbox_event`. All three, or none. If the key INSERT fails because the key
   exists, the request answers from the existing record instead (section 1.6).
5. **`corebanking/CoreBankingClient`** asks for the debtor account's status, **outside any transaction**,
   with timeouts, one retry and a circuit breaker (section 1.8). "No answer" comes back as an empty result.
6. **T2** (`PaymentService.finish`): lock the payment row (`SELECT ... FOR UPDATE`), move it forward:
   RECEIVED becomes VALIDATED or REJECTED according to core banking's answer; VALIDATED becomes BOOKED if
   the execution date is today (`processing/Booking`). Then render the HTTP answer
   (`SubmissionResponses`) and store it with the key, in the same transaction.
7. The controller sends that answer: 201 with `Location: /payments/{id}`, 202, or a 422 problem.

Three background tasks finish the story:

- **`processing/CatchUpJob`**, every 2 s: payments still RECEIVED, or VALIDATED and due today, untouched
  for 30 s, oldest first, 100 per run. It calls `PaymentService.advance`, which repeats steps 5 and 6
  without an HTTP answer (the answer was given long ago).
- **`events/OutboxRelay`**, every 500 ms: publishes unpublished outbox rows to Kafka (section 1.10).
- **`reporting/PaymentCreatedListener`**: consumes the events and keeps daily totals.

### 1.3 Validation: refuse bad input before it costs anything

- **IBAN** (`validation/Iban`): the shape (two letters, two digits, 11 to 30 letters or digits), the exact
  length for its country (France 27, Germany 22 ...), then **mod-97**. Move the first four characters to
  the end, replace each letter by a number (A=10 ... Z=35) and divide the resulting huge number by 97: the
  remainder must be 1. Worked example with the demo IBAN `FR7699999000010000000000115`:
  `99999000010000000000115FR76` becomes `99999000010000000000115152776` (F=15, R=27), and that number
  modulo 97 is 1. Change the final 5 into a 2 and the remainder becomes 77: refused. The number has up to
  60 digits, too big for a `long`, so the code keeps only the running remainder `(r * 10 + digit) % 97`.
- **BIC** (`validation/Bic`): 8 or 11 characters: 4 letters for the bank, 2 for its country (must be a
  real ISO 3166 code, plus XK for Kosovo, which SWIFT uses), 2 for the location, optionally 3 for the
  branch.
- **Amount**: a JSON string (a JSON number passes through binary floating point in many clients). Above
  zero, at most the currency's decimals: `"10.001"` EUR is refused, `"1000"` JPY is fine, `"1000.5"` JPY is
  not. Supported currencies: EUR, USD, GBP, CHF, JPY.
- **Dates**, judged in Paris time (`validation/CutOffPolicy`, `BusinessCalendar`): a requested date in the
  past or more than 90 days ahead is refused. A payment for today received at or after 16:00:00 moves to
  the next day; any date that is not a business day moves to the next business day. A request validated at
  23:59:59.999 that reaches the service after midnight simply counts as today's.
- **Names and remittance**: at most 140 characters, and no control characters: a newline inside a name
  could forge a fake line in a log file.

Validation runs before the service, so a 400 never claims the idempotency key: the client can fix the body
and send it again with the same key.

### 1.4 Who may call: OAuth2 tokens

The caller first asks Keycloak for a token with its client id and secret (the *client credentials* grant).
The token is a JWT signed by Keycloak. The service, an *OAuth2 resource server*, downloads Keycloak's public
keys once (JWKS) and then checks every token by itself: the signature, the expiry (with 60 s tolerance for
clock differences), the issuer, the audience (`payments-api` must be in it) and the scope:
`payments:write` to create a payment, `payments:read` to read one. Two clients exist: `payments-client`
(read and write) and `payments-reader` (read only).

The token's client id (`azp`) owns the payment. Reading another client's payment answers **404, not 403**:
a 403 would confirm that the payment exists. This attack, guessing other people's object ids, is OWASP's
number one API risk (BOLA, broken object level authorisation). CSRF protection is off because there are no
cookies: a browser cannot attach a bearer token to a forged request by itself.

The first request after a start took 2.5 to 3 s in the smoke runs (downloading the keys, JIT compilation);
the next ones take milliseconds. That is why the load test begins with a 20 s warm-up that is not measured.

### 1.5 Errors as problem details (RFC 9457)

Every error answer has the same JSON shape (media type `application/problem+json`): `type` (a URI naming
the kind of problem), `title`, `status`, `detail` (for a human), plus our own `code` (`PAY-400-VALIDATION`
...) and `correlationId`. A validation problem adds `errors`, a list of `{pointer, detail}`, the shape the
RFC itself uses as its example. An error **never repeats the IBAN, BIC, name or remittance text** it
refuses: those may be personal data, and the answer is often copied into tickets and logs. It says only what
the client must fix, for example "EUR allows at most 2 decimal place(s), got 10.001". A 500 says only "Internal error" and the correlation id;
the stack trace goes to the log, where support finds it by that id.

### 1.6 Idempotency, and the race that proves it

The table `idempotency_record` has the primary key `(client_id, idempotency_key)`. Claiming a key is an
INSERT. When two requests with the same key arrive together, PostgreSQL makes the second INSERT wait for
the first transaction to finish, then fails it with a duplicate key. No Java lock is involved, so this
also works with several servers. The loser reads the winner's record and answers, in this order:

1. different fingerprint (a SHA-256 of the normalised instruction): **409 key reused**, "use a new key";
2. the winner has finished: **the stored answer again**, same status and same bytes, plus the header
   `Idempotent-Replayed: true`;
3. the winner is still working: **409 in progress**, `Retry-After: 1`, with the payment id.

If the winner's process died between T1 and T2, its key would stay "in progress" forever. So a key unfinished
for more than 30 s (the lease) may be taken over by a retry, which finishes **the same payment** (T1 stored
it) instead of creating a second one.

The proof, `PaymentApiIT` on PostgreSQL: 16 threads wait at a `CyclicBarrier` and send the same request at
the same instant, 50 times. Result: exactly 50 payments, 50 answers 201 and 750 answers 409 in progress.
Why no replays? The losers' INSERTs wait for the winner's T1 to commit; by then the winner is in T2 (calling
core banking, booking), so the losers find the key in progress.

### 1.7 Booking, and optimistic locking

`processing/Booking` loads both accounts and lets Project 1's `Account` decide: no overdraft (AM04), same
currency (AM03). If the creditor's IBAN is held here, the money goes to that account (on-us); otherwise to
the clearing account of the currency, from which it would leave for the other bank.

Two payments may debit the same account at the same moment. Accounts carry a `@Version` column, and
Hibernate's UPDATE says `... WHERE id = ? AND version = ?`. The second writer updates 0 rows and gets an
`OptimisticLockException`; its whole T2 rolls back (no balance, no entry, no stored answer) and is tried
again after a random pause ("full jitter": up to 10, 20, 40 ... 320 ms), at most 8 times. If every attempt
loses, the payment stays VALIDATED and the answer is 202; the catch-up job books it moments later. This
is *optimistic* locking: no one waits, and a conflict is paid for by a retry.

The payment row itself is locked *pessimistically* (`SELECT ... FOR UPDATE`) before it moves on, because
the request, the catch-up job and another server's job could all try to move the same payment. They take
turns, and each sees what the previous one did. A unique `entry_ref` on ledger entries is the last line of
defence: a payment can never be booked twice, whatever the code above does. (With the lock removed on
purpose, `CatchUpRaceIT` fails on exactly that unique key.)

`OptimisticLockingIT` measures the weak spot: 80 payments from **one** account at once. The final run
booked 76, left 4 VALIDATED for the catch-up job and caught 228 version conflicts (70 to 76 booked and 228
to 261 conflicts across four runs); the balances were exact to the cent every time. A very hot account serialises everything; the clearing account would be the hottest of all,
so booking never updates its balance row: it only writes entries, and the end-of-day job sums them.

### 1.8 Core banking: timeouts, retry, circuit breaker

A remote call can fail in three ways: an error, a wrong answer, or **no answer at all**. The third is the
dangerous one, because the caller waits. The client (`corebanking/CoreBankingClient`) has three defences:

- **Timeouts**: 1 s to connect, 2 s to answer. Without them a thread could wait forever.
- **Retry**: 2 attempts, about 200 ms apart, randomised by ±50 % so that many clients do not retry in
  lockstep. Only "no answer" is retried; a 404 is an answer (the account is not ours).
- **Circuit breaker** (Resilience4j): it watches the last 20 calls. Once at least 10 were made and half
  failed or took 1 s or more, it **opens**: for 10 s every call is refused at once, without touching the
  network. Then it lets 3 trial calls through (**half-open**): if they succeed it **closes** again,
  otherwise it opens for another 10 s.

The order matters: retry outside, breaker inside, so each attempt counts towards opening the breaker. A
refusal by the open breaker is never retried: the breaker has just said core banking is sick, and retrying
would only wait longer. Worst case for one check without the breaker: about 4.2 s, far below the 30 s lease.

"No answer" is not "no". A timeout or an open breaker never rejects a payment: it stays RECEIVED, the
client gets 202 at once, and the catch-up job asks again later. Only a real answer rejects: blocked (AC06),
closed (AC04), not held here (AC01).

The breaker has no health indicator on purpose: an open breaker must not make this service "unhealthy",
or an orchestrator would restart healthy instances because a dependency is down.

### 1.9 The B03 incident, reproduced: the proof that the breaker matters

Chapter B03 reconstructs an incident from logs: core banking stopped answering, each request waited 5 s,
retried, waited 5 s more, and held a database connection all along. The pool ran dry and even requests that
never needed core banking failed. One slow dependency became a full outage: a **cascading failure**.

`scripts/breaker-experiment.ps1` recreates it. Core banking answers in 3 s (after our 2 s timeout), k6 sends
20 payments/s and 5 reads/s for 60 s, and the service has 40 request threads. It runs twice, breaker off,
then on:

- **Off**: 90.0 % of payments and **83.3 % of reads** failed, although reads never call core banking; p95
  10 s; on average 39.2 of 40 threads busy. Every thread was stuck waiting on core banking, and the reads
  queued behind them. Here the pool that ran dry is the thread pool, not the database pool: this service
  calls core banking outside any transaction, so it holds no connection while it waits.
- **On**: 0 errors, payments p95 244 ms, reads p95 13 ms, 3.2 threads busy on average. 2121 calls were
  refused at once instead of waiting 2 s each.
- Both: all 1202 payments booked in the end.

A second lesson hides in the "off" column: 1081 payments were **created although the caller saw an error**.
The caller cannot know whether the payment exists. Retrying with the **same** Idempotency-Key is safe: it
returns the stored answer. Retrying with a new key would pay twice.

### 1.10 Events: the outbox, Kafka, and a consumer that counts once

Other systems want to know about new payments. Sending to Kafka inside the request looks simple but is a
**dual write**: PostgreSQL and Kafka share no transaction. If the process dies between the two, the
payment exists without its event, or (sending first) an event announces a payment that was rolled back.

The **transactional outbox** fixes it: the event is a row in `outbox_event`, written in T1 together with
the payment (`OutboxWriter` refuses to run outside a transaction). The **relay** (`events/OutboxRelay`,
every 500 ms) selects up to 100 unpublished rows with `FOR UPDATE SKIP LOCKED` (two relays skip each other's
rows instead of waiting), sends them all, waits once for Kafka's acknowledgements (at most 10 s per run),
and marks them published. A crash after Kafka's acknowledgement but before the commit sends the event again
next time: delivery is **at least once**, never "exactly once".

So the consumer must tolerate duplicates. `reporting/PaymentCreatedListener` adds each event to daily totals
(count and amount per date and currency). Counting is not idempotent, which is exactly why it first inserts
the event id into `processed_event` with `ON CONFLICT DO NOTHING`, in the same transaction as the count: a
duplicate inserts nothing and is skipped. A message that cannot be read is retried twice, 500 ms apart
(not at all if it is malformed JSON: a bad message stays bad), then moved to the **dead-letter topic**
`payments.payment-created.DLT` on the same partition, with headers saying why. The partition keeps moving.

Events carry **masked** IBANs: no consumer needs the full number, and data that is never sent cannot leak.
The Kafka key is the payment id, so all events of one payment land on one partition, in order.

### 1.11 End of day with Spring Batch

`docker compose --profile tools run --rm eod` runs the same image with the profile `eod`. The job has one
identifying parameter, the business date, and two steps:

1. **markUnprocessed**: reads, 100 at a time, the payments still RECEIVED or VALIDATED with an execution
   date up to that day, and stamps `eod_unprocessed_on`. It does not change their status: a batch job does
   not decide about money; it lists what operations must look at.
2. **postClearingBalances**: sets each clearing account's balance to the sum of its entries (safe to run
   twice: a sum, not an addition).

Spring Batch records every run in its own tables. A date that completed cannot run again (the runner says so
and exits 0); a date that failed restarts at the failed step. Exit codes are for the scheduler that would
start this job at night: 0 closed, 3 closed but payments still waiting, 1 failed.

### 1.12 Logs, metrics, alerts

**Logs** are JSON, one object per line (Spring Boot's ECS format), so tools can search by field. Every line
of a request carries its correlation id, and the catch-up job reuses the payment's original id, so one search
shows a payment's whole story. IBANs are always masked (`FR76****0115`): the `Iban` type's `toString()`
masks, so a log line cannot print a full number by mistake.

One real line, written during the alert drill (shown on several lines here; in the log it is one line):

```json
{
  "@timestamp": "2026-12-09T11:57:12.196484927Z",
  "log": { "level": "INFO", "logger": "com.example.payments.processing.PaymentService" },
  "process": { "pid": 1, "thread": { "name": "http-nio-8080-exec-33" } },
  "service": { "name": "payments-service", "version": "0.1.0-SNAPSHOT", "node": {} },
  "message": "payment 203ee8d5-0898-4c2d-bff6-22e0db26b8fd received: EUR 7.00 from FR76****0309 to DE59****1001, execution date 2026-12-09",
  "correlationId": "d5401751-c78d-480c-af6d-dea3a1552642",
  "ecs": { "version": "8.11" }
}
```

To read that payment's whole story, search for its correlation id:
`docker compose logs payments | Select-String 'd5401751-c78d-480c-af6d-dea3a1552642'`.

**Metrics** (Micrometer) are served at `/actuator/prometheus` on the management port 9091, which has its own
small thread pool: when the API's 40 threads are saturated, the metrics remain readable. Prometheus scrapes
every 5 s. Key series: `http_server_requests_seconds` (with fixed latency buckets from 5 ms to 10 s),
`tomcat_threads_busy_threads`, `resilience4j_circuitbreaker_state`, `payments_corebanking_requests_seconds`,
`payments_booking_conflicts_total`, and four backlog gauges computed by `monitoring/BacklogMetrics`: how many
payments wait and how old the oldest is; the same for the outbox. Those gauges query the database every 10 s
on a background thread, never during a scrape: a slow database must not make the metrics endpoint slow at
the worst possible moment. If the database cannot be read, they say NaN ("unknown"), not an old number.

**Alerts** wake someone, so they must mean "customers are hurt", not "something looks odd". Two rules
(`infra/prometheus/alerts.yml`):

1. **PaymentSubmissionsFailing**: more than 5 % of `POST /payments` in 5 minutes were 5xx or slower than
   1 s, and at least 3 of them (so a single slow request at night does not page); or the service cannot be
   scraped. For 5 minutes.
2. **PaymentsStuck**: the oldest payment that should be moving was received more than 10 minutes ago. For
   2 minutes (at midnight, post-dated payments briefly look old until the catch-up job books them).

An open breaker, a growing outbox or booking conflicts are **causes**: they are on the dashboard, not on the
pager. The rules are tested like code: `alerts.test.yml` feeds made-up series to promtool and checks when
each alert fires (9 tests). Then `test-alerts.ps1 -Mutations` breaks the rules 10 ways and checks that a
test fails every time: proof that each part of each rule is guarded. Finally `alert-drill.ps1` makes both
alerts fire on the real stack. In the drill, PaymentsStuck fired 12 min 17 s after a payment got stuck and resolved 17 s after core banking recovered; PaymentSubmissionsFailing fired 5 min 6 s after the service stopped and resolved 5 s after it was ready again.

### 1.13 Tests: what each kind proves

- **Unit tests** (`*Test`, Surefire): plain JUnit and Mockito, or Spring tests on H2 in PostgreSQL mode.
  Fast; they cover the rules: IBAN, BIC, cut-off, fingerprints, problem bodies, the client's breaker
  behaviour against a programmable fake server.
- **Integration tests** (`*IT`, Failsafe): Testcontainers starts a real PostgreSQL 17 and a real Kafka;
  the tests go through HTTP with real tokens from a local test issuer. Only a real database shows real
  locking: H2 does not behave like PostgreSQL under concurrency. The race tests release many threads at
  once with a `CyclicBarrier` and count the outcomes.
- **Schema contract**: the same test methods run on H2 and on PostgreSQL, proving that the SQL is portable.
- **Metrics contract** (`MetricsContractIT`): reads the alert rules and the dashboard, extracts the 17 metric
  names they use, and checks that the service publishes every one. A renamed metric would otherwise turn an
  alert silently blind.
- **Coverage**: JaCoCo merges unit and integration tests; the build fails below 80 % of lines in any module.

### 1.14 Suggested reading order for the code

1. `api/PaymentRequest`, `api/PaymentController`: what comes in and goes out.
2. `validation/Iban`, `Bic`, `CutOffPolicy`, `api/PaymentRulesValidator`: the rules.
3. `processing/PaymentService`: the heart, T1, core banking, T2. Then `idempotency/IdempotencyStore`.
4. `processing/Booking` and `domain/AccountEntity`: money and `@Version`.
5. `corebanking/CoreBankingClient`: timeouts, retry, breaker.
6. `events/OutboxWriter`, `OutboxRelay`, `reporting/PaymentCreatedListener`: the event path.
7. `eod/EndOfDayJobConfig`, `EndOfDayRunner`; `monitoring/BacklogMetrics`; `infra/prometheus/alerts.yml`.
8. The tests whose names end in `IT`, each with its `RESULT` line.

## 2. Decisions and why

### API and validation

- **Amount as a JSON string; numbers and booleans refused for text fields.** JavaScript and many JSON
  libraries hold numbers as binary floating point: 0.1 + 0.2 is not 0.3. Text keeps every digit.
- **Unknown fields, duplicate keys and trailing text are errors.** A typo such as `remitanceInformation`
  would otherwise be dropped silently, and the creditor would see no invoice number.
- **Idempotency-Key required, 8 to 64 characters of `[A-Za-z0-9._:-]`.** The minimum length catches
  counters such as "1", which collide across days and clients.
- **Field annotations plus one class-level rule.** Field checks are reusable; cross-field rules (currency
  decides the decimals) need the whole object. The class-level validator gets the supported currencies and
  the clock from Spring, so tests can move the clock. Each mistake is reported once.
- **Errors as RFC 9457 problems with a stable `code`** and the correlation id. Clients switch on the code,
  humans read the detail, support searches the id. Problem type URIs use an `example.com` placeholder; a
  real API would publish one documentation page per type.
- **Cut-off at 16:00:00.000 inclusive, judged in Europe/Paris.** "At or after" is the safe reading; Paris
  time makes the rule independent of the server's time zone and correct across daylight-saving changes.
- **Responses mask IBANs.** Answers are copied into logs and tickets, and stored for replays.
- **`Location` is relative** (`/payments/{id}`): correct behind a proxy that changes the host name.

### Security

- **Resource server with JWT validated locally** (JWKS fetched once, cached): no call to Keycloak per
  request. Checked: signature, expiry and not-before with 60 s skew, issuer, audience `payments-api`,
  presence of `azp`.
- **Deny by default.** Only `POST /payments` (write scope), `GET /payments/*` (read scope) and health,
  info and prometheus on the management port are open; everything else is refused.
- **404 for other clients' payments** (BOLA). **CSRF off**: stateless bearer tokens, no cookies.
- **401 and 403 as problem details**, after Spring's own handlers have set `WWW-Authenticate` (RFC 6750),
  so clients get both the standard header and our usual body.
- **Keycloak realm in git** (`infra/keycloak/payments-realm.json`): own client scopes `payments:read` and
  `payments:write`, an audience mapper, 15-minute tokens, and a fixed host name so tokens carry the same
  issuer from the host and from inside Docker.

### Idempotency

- **The database decides the race** (primary key), not a Java lock: correct across servers.
- **Fingerprint = SHA-256 of the normalised instruction** (compact IBAN, trimmed names, amount at the
  currency's scale), fields joined by the ASCII unit separator, which validation forbids inside fields, so
  two different requests can never produce the same joined text.
- **The answer is stored in the same transaction as the booking**: the ledger and the stored answer can
  never disagree. A replay returns the original answer even if the payment moved on since (202 then booked
  later); `GET` shows the current status.
- **30 s lease**, longer than the slowest possible request (about 4.2 s of core banking): only a request that
  really died is taken over, and the taker resumes the same payment.
- **No foreign key from the key to the payment**: the key is claimed first in the same transaction; a check
  constraint says that a completed key has a stored answer.

### Booking and locking

- **Two transactions with the core banking call between them.** A slow core banking holds a thread, never a
  connection (and `open-in-view` is off, so no connection is held across the request either).
- **Optimistic locking on accounts, with full-jitter retries, 8 attempts, then 202 instead of 500.** A busy
  account is a normal situation, not an error; the catch-up job finishes the payment.
- **`hibernate.order_updates=true`**: UPDATEs in primary-key order, so two bookings lock accounts in the
  same order and cannot deadlock. The retry also catches the deadlock loser (`ConcurrencyFailureException`).
- **`SELECT ... FOR UPDATE` on the payment** before every move; **unique `entry_ref`** as the last defence.
- **Clearing account: entries only.** Updating its balance per payment would make every outgoing payment
  wait for the same row.
- **Reject reasons are ISO 20022 codes** (AC01, AC04, AC06, AM03, AM04), the codes a pacs.002 status
  report would carry.
- **Booking only on the execution date**: after the cut-off or future-dated means 202 VALIDATED (in banks,
  "warehoused").
- **Demo accounts created by an ApplicationRunner in the `demo` profile, not by a migration.** Migrations
  are the schema of every environment; test data does not belong there.

### Core banking and resilience

- **Order: retry, then breaker, then the HTTP call with timeouts.** Every attempt counts towards opening the
  breaker; a refusal by the open breaker is never retried.
- **Timeouts 1 s connect, 2 s answer; 2 attempts with randomised back-off.** Short enough to fail fast,
  long enough for a healthy core banking (20 to 30 ms in our fake).
- **Breaker: last 20 calls, at least 10, opens at 50 % failures or 50 % slow calls (1 s), open for 10 s,
  3 trial calls.** Only "no answer" counts as a failure; a 404 is a valid answer.
- **No answer means 202 RECEIVED, not a rejection**; the catch-up job asks again.
- **Breaker switchable only for the experiment** (`PAYMENTS_CIRCUIT_BREAKER_ENABLED`); the service logs a
  warning at start when it is off.
- **40 request threads** (Tomcat's default is 200), so the experiment saturates them on a laptop.
  **Platform threads, not virtual threads**: the experiment is about a bounded pool. With virtual threads
  the cascade moves elsewhere: the database pool, memory, or core banking itself.
- **No breaker health indicator** (see 1.8). **Correlation id forwarded** to core banking.

### Events and end of day

- **Transactional outbox, relay with `SKIP LOCKED`, one 10 s wait per run.** A run never waits longer than
  10 s whatever the number of events; an unacknowledged event stays pending and is sent again.
- **Producer `acks=all` and idempotence on**: Kafka itself drops the duplicates caused by the producer's own
  retries.
- **Event = JSON with `schemaVersion: 1`, amount as text, masked IBANs**; consumers are tolerant readers
  (ignore unknown fields), unlike the public API, which refuses them.
- **De-duplication by event id in the same transaction as the effect.** **Dead-letter topic** after 2
  retries; malformed messages and invalid events are not retried.
- **Topics declared by the application** (3 partitions, replication factor 1 locally); automatic topic
  creation is off in Kafka, so a typo in a topic name fails loudly.
- **Spring Batch for end of day**: restartable, one run per business date, chunked commits. Flyway owns the
  batch tables too (their official DDL copied into V4 for H2 and PostgreSQL).
- **The job marks payments, it does not change their status**; exit codes 0, 3, 1 for the scheduler.

### Observability

- **ECS JSON logs**, correlation id in every line, IBANs masked by the type itself.
- **Backlog gauges computed every 10 s, never during a scrape**; NaN when unknown; `max()` across instances
  in rules and panels (every instance reports the same database-wide number, and `max` skips NaN).
- **Fixed latency buckets (11, from 5 ms to 10 s)** instead of the ~70 of a percentile histogram: enough for
  the dashboard's percentiles and the exact 1 s bucket the alert needs, at a fraction of the series.
- **Two alerts on symptoms**, each with a runbook link, unit tests and mutation tests; causes go to the
  dashboard. **No Alertmanager** locally.
- **Metrics on a separate management port** with its own threads: readable when the API is saturated.
- **Grafana provisioned from files** (data source and dashboard in git, no clicking), anonymous read-only
  access, analytics and update checks off. The dashboard JSON is generated by `make_dashboard.py`.

### Tests and tooling (minor defaults picked for you)

- Ports moved off busy defaults: PostgreSQL 15432, core banking 8099, management 9091; all bound to
  127.0.0.1.
- The services first ran in Compose from the jars Maven built; Project 3 added the multi-stage `Dockerfile`
  and Compose now runs its images (`docker compose up -d --build`).
- Integration tests run on a fixed business morning (`business-clock-start`), so results do not depend on
  the hour of the build.
- Background jobs are off in tests (`payments.scheduling.enabled=false`); tests call the job directly, so
  nothing changes balances while a test counts them. Kafka listeners are off by default in test contexts
  (each cached context would join the consumer group and steal partitions); the event test starts the one
  it needs.
- Testcontainers starts PostgreSQL and Kafka in parallel. JaCoCo ignores the `*Application` classes: their
  `main` only starts Spring (and, in the `eod` profile, hands the job's exit code to the operating system).
- Scripts are plain ASCII (Windows PowerShell 5.1 misreads UTF-8 without a BOM) and call Docker through an
  `Invoke-Docker` helper, because PowerShell 5.1 turns Docker's progress messages on stderr into errors.
- Grafana 13.3.3 (a patch release) rather than the 13.4.0 published the day before; Prometheus 3.16.0.

## 3. Glossary

**Payments and banking**

- **ISO 20022**: the international standard for financial messages. **pacs.008**: its bank-to-bank
  customer credit transfer. **pacs.002**: the status report that answers it (accepted, rejected + reason).
- **IBAN, BIC**: see 1.1. **Mod-97**: the IBAN checksum (ISO 7064), see 1.3.
- **Debtor, creditor**: who pays, who receives. **Remittance information**: the payer's note to the payee.
- **Execution date, cut-off, business day, TARGET2**: when money moves; the daily deadline; a day banks
  settle; the euro area's settlement system, whose holiday calendar we use.
- **Booking, ledger entry, double entry**: recording a payment as a debit and a credit that sum to zero.
- **On-us**: payer and payee at the same bank. **Clearing account**: where money for other banks collects
  before it is sent on.
- **Core banking**: the bank's system of record for accounts. **Warehoused payment**: accepted now,
  executed on a later date.
- **Reason codes**: AC01 incorrect account, AC04 closed, AC06 blocked, AM03 currency not allowed, AM04
  insufficient funds.
- **End of day (EOD)**: the nightly close: list what did not complete, post balances.

**HTTP and API**

- **Idempotent**: doing it twice has the same effect as once. **Idempotency key**: the client's id for one
  intended operation. **Fingerprint**: a hash of the request, to detect a key reused for something else.
- **Replay**: answering a repeated request with the stored answer. **Lease**: how long a claim is honoured
  before others may take over.
- **RFC 9457 problem details**: the standard JSON error format. **JSON pointer**: a path into a JSON
  document, such as `#/debtor/iban` (the `#` form is the one used inside a URI).
- **201 / 202 / 409 / 422**: created / accepted, not finished / conflict with the current state / well
  formed but refused by a business rule.
- **Correlation id**: one id carried by every log line of one request (and onwards to core banking).
- **DTO**: a data transfer object; here Java records for the request and the answer, never the entities.

**Security**

- **OAuth2**: a standard for granting access with tokens. **Client credentials grant**: a program gets a
  token with its own id and secret. **Resource server**: the API that checks tokens.
- **JWT**: a signed JSON token. **Claims**: its fields: `iss` issuer, `aud` audience, `exp` expiry, `azp`
  the client it was issued to, `scope` the permissions. **JWKS**: the issuer's public keys, by URL.
- **Keycloak**: an open-source identity server that issues the tokens. **Realm**: one isolated set of
  clients, users and scopes in Keycloak.
- **BOLA**: broken object level authorisation, reading someone else's object by guessing its id.
- **CSRF**: a forged request that rides on a browser's cookies; irrelevant without cookies.

**Data and concurrency**

- **Transaction**: a group of changes that all happen or none do. **Commit, rollback**.
- **Unique constraint, primary key**: the database refuses a second row with the same value.
- **Optimistic locking**: no lock; detect a concurrent change by a version number and retry. `@Version`.
- **Pessimistic locking**: lock the row first (`SELECT ... FOR UPDATE`); others wait.
- **`SKIP LOCKED`**: skip rows another transaction holds instead of waiting for them.
- **Deadlock**: two transactions each waiting for the other's lock. Prevented by a fixed lock order.
- **Hot account / hot row**: one row that many transactions want at once.
- **Full jitter**: retry after a random pause between 0 and a growing cap.
- **Flyway, migration**: versioned SQL scripts that build the schema, run in order, never edited once
  applied (a checksum detects edits).
- **JPA, Hibernate, entity, repository**: the Java persistence standard, its implementation, a class mapped
  to a table, an interface that loads and saves entities.
- **Open session in view**: keeping a database session open for the whole HTTP request; off here.
- **H2**: an in-memory database for fast tests. **Testcontainers**: real services in Docker for tests.

**Resilience**

- **Timeout**: the longest you wait. **Retry, back-off**: try again, after a pause that grows.
- **Circuit breaker**: stops calling a dependency that keeps failing; states closed, open, half-open.
- **Cascading failure**: one slow or failed component exhausts a shared resource (threads, connections)
  and brings down parts that did not depend on it.
- **Thread pool, saturation**: a fixed set of worker threads; saturated when all are busy and work queues.
- **Bulkhead**: separate pools so one kind of work cannot take all the capacity.
- **Virtual threads**: Java 21's cheap threads, scheduled by the JVM; they move the limit, they do not
  remove it.
- **Catch-up job**: a scheduled task that finishes work interrupted earlier.

**Messaging**

- **Kafka, topic, partition, offset**: a distributed log; a named stream; one ordered shard of it; a
  record's position in a partition.
- **Producer, consumer, consumer group, lag**: writer; reader; readers that share a topic's partitions;
  how far behind they are.
- **Key**: decides the partition; the same key keeps its records in order.
- **acks=all, idempotent producer**: the broker confirms only once all replicas have the record; Kafka
  removes duplicates caused by the producer's retries.
- **Dual write**: writing to two systems without a shared transaction. **Transactional outbox**: write the
  event into your own database in the same transaction, publish it later. **Relay**: the publisher.
- **At-least-once delivery**: never lost, sometimes duplicated. **Idempotent consumer**: one whose effect
  does not change when a message arrives twice.
- **Dead-letter topic (DLT)**: where unprocessable messages go, so the rest keeps flowing. **Poison
  message**: one that fails every time. **Tolerant reader**: ignores fields it does not know.
- **KRaft**: Kafka's built-in metadata quorum (no ZooKeeper).

**Batch**

- **Spring Batch job, step, chunk**: a named process; one phase of it; a group of items committed together.
- **Job instance, job parameters, job repository**: one run per identifying parameters (here the business
  date); the parameters; the tables recording every run, which make restarts possible.
- **Keyset paging**: reading page after page with `WHERE id > last_id`, stable while rows change.
- **Exit code**: the number a process returns to whoever started it; 0 means success.

**Observability**

- **Structured logs, ECS**: logs as JSON fields; Elastic Common Schema, one common field naming.
- **MDC**: the per-thread map whose values (the correlation id) the logger adds to every line.
- **Micrometer**: Spring's metrics library. **Counter, gauge, timer, histogram, bucket**: a count that only
  grows; a current value; durations; counts of observations per range; one range (`le` = less or equal).
- **Prometheus, scrape, PromQL**: the time-series database that pulls metrics over HTTP every few seconds,
  and its query language. **`rate`**: per-second increase over a window. **`histogram_quantile`**: a
  percentile estimated from buckets.
- **Percentile (p50, p95, p99)**: the latency that 50 %, 95 %, 99 % of requests beat. Averages hide the
  slow minority; percentiles show it.
- **Recording rule**: a query Prometheus precomputes under a new name. **Alert rule, `for`**: a condition
  that must stay true for that long before the alert fires; **pending** before that, **firing** after.
- **promtool**: Prometheus's checker and rule test runner. **Alertmanager**: the component that routes
  alerts to people (not used here).
- **Grafana, provisioning**: dashboards; loading data sources and dashboards from files at startup.
- **SLI, SLO, error budget, burn rate**: what you measure, the target, the failures you can afford, how fast
  you spend them.
- **Symptom vs cause alerting**: page on what users feel; show causes on dashboards.
- **Runbook**: the steps for an alert, written before it fires.

**Testing and tooling**

- **Unit vs integration test**: one class with fakes vs several parts with real infrastructure. Maven runs
  them with Surefire (`*Test`) and Failsafe (`*IT`).
- **Mockito**: fakes for collaborators. **AssertJ**: readable assertions. **Awaitility**: wait until a
  condition holds, with a timeout. **CyclicBarrier**: makes threads wait for each other, then release
  together.
- **Coverage, JaCoCo**: which lines the tests ran. **Mutation testing**: break the code (or the rules) on
  purpose and check that a test fails; coverage says a line ran, a mutation says a test would notice.
- **k6, constant arrival rate, VU**: a load-testing tool; sending N requests per second whatever the
  answers' speed (unlike a fixed number of users, which slows down when the server does); a virtual user.
- **Docker Compose, profile**: the local stack in one file; services started only on request (`tools`).

## 4. Ten interview questions with model answers

**1. How do you stop a payment from being made twice when the client retries, or sends two copies at once?**
With an idempotency key. The client sends a unique key per intended payment; the service claims it with an
INSERT into a table whose primary key is (client, key), in the same transaction that stores the payment.
The database lets exactly one INSERT through, even for two requests on two servers in the same millisecond.
The loser compares a fingerprint of its body with the stored one: different means the key was reused, 409;
same and finished means I return the stored answer byte for byte; same and still running means 409 with
Retry-After. I proved it with 16 threads released together by a barrier, 50 times on PostgreSQL: exactly 50
payments, every other answer a 409.

**2. Where did you use optimistic locking and where pessimistic, and why?**
Optimistic on accounts: each has a version column, the UPDATE checks it, and a conflict rolls back the
whole booking transaction, which I retry with a random back-off, up to 8 times; nobody waits while nothing
collides, which is the common case. Pessimistic on the payment row, `SELECT ... FOR UPDATE`, because the
request, the catch-up job and another server could move the same payment at once and must take turns. And a
unique constraint on ledger entry references as the last line of defence. Optimistic locking's weak spot is
a hot account: 80 simultaneous payments from one account caused 228 to 261 conflicts per run, which is why the
clearing account only receives entries and never updates its balance per payment.

**3. What is a cascading failure, and how did you show that your circuit breaker prevents it?**
A slow dependency holds a shared resource until it runs out, so parts of the service that never use the
dependency fail too. I reproduced the B03 incident: core banking answering in 3 s, 20 payments and 5 reads
per second, 40 request threads. Without the breaker 90 % of payments and 83 % of reads failed, with 39 of
40 threads busy on average; reads never call core banking, they just could not get a thread. With the
breaker: 0 errors, payment p95 244 ms, about 3 threads busy. The breaker opens when half the recent calls
fail or are slow, refuses calls instantly for 10 s, then tests with 3 calls. And no payment was lost: the
breaker answers 202 and the catch-up job books the payment when core banking is back.

**4. A dependency does not answer. What should the API return, and how do timeouts, retries and the breaker
fit together?**
"No answer" is not "no": I must not reject the payment, because core banking may simply be slow. The
payment stays RECEIVED, the client gets 202 Accepted at once, and a background job asks again later. The
call itself has a 1 s connect and 2 s read timeout, one retry with randomised back-off, and the retry sits
outside the breaker so each attempt counts towards opening it. A refusal by an open breaker is never
retried. The worst case for one check is about 4.2 s, below the 30 s idempotency lease, so a slow request is
never mistaken for a dead one.

**5. Why not send the event to Kafka directly in the request?**
Because it is a dual write: PostgreSQL and Kafka have no shared transaction. If the process dies between
the two writes, I get a payment without an event, or an event for a payment that was rolled back. With the
transactional outbox, the event is a row written in the same transaction as the payment; a relay publishes
it afterwards and marks it sent. It can send twice (crash after Kafka's acknowledgement, before the commit),
so delivery is at least once, and the consumer must de-duplicate. I tested two relays racing over 300
events: 300 records on Kafka, no duplicates, because `SKIP LOCKED` makes them take different rows.

**6. How does your consumer deal with duplicates and with a message it cannot read?**
Duplicates: in the same transaction as the effect, it inserts the event id into a processed-events table
with `ON CONFLICT DO NOTHING`; if nothing was inserted, the event was seen before and is skipped. A test
delivers the same event twice and checks it is counted once. Unreadable messages: the error handler retries
twice, except for malformed JSON or invalid events, which will never succeed, then publishes the message to
a dead-letter topic with headers giving the original offset and the exception. The test puts a broken
message in front of a valid one on the same partition: the broken one lands in the DLT and the valid one is
still counted, so one poison message does not block the partition.

**7. How do you make a nightly batch job safe to run again?**
Spring Batch records every run in its job repository, one job instance per business date. A date that
completed is refused; a date that failed restarts at the failed step, not from scratch. Each step is
idempotent anyway: marking keeps the first date it set, and the clearing balance is set to the sum of the
entries rather than incremented. Commits happen per chunk of 100, so a crash loses at most one chunk of work.
And the process returns an exit code a scheduler understands: 0 closed, 3 closed with payments still
waiting, 1 failed. On PostgreSQL, 250 waiting payments were marked in 3 chunk commits.

**8. Which alerts would you want at 3 a.m., and how do you know they work?**
Alerts on symptoms customers feel: payments failing or slow (more than 5 % 5xx or over 1 s for 5 minutes,
or the service unreachable), and payments not moving (the oldest waiting payment older than 10 minutes). A
breaker opening is a cause; it goes on the dashboard. I test the rules like code: promtool runs 9 tests with
made-up series, then I break the rules 10 ways on purpose and check that some test fails each time; one
mutation exposed a test that did not really test the "at least 3 failures" guard. Finally a drill makes both
alerts fire on the real stack. In the drill the stuck-payments alert fired 12 minutes after a payment got stuck and the failing alert 5 minutes after I stopped the service: what the thresholds and `for` durations predict, plus a few seconds of detection.

**9. How is the API secured, and what does a client see when something goes wrong?**
It is an OAuth2 resource server: tokens are JWTs from Keycloak, checked locally with Keycloak's public keys:
signature, expiry, issuer, audience, and a scope per operation. The client id in the token owns the
payment, and another client's payment answers 404 rather than 403 so that ids cannot be probed. Errors
follow RFC 9457: a JSON problem with type, title, status, detail, a stable error code and the correlation
id; validation errors list each field by JSON pointer and never repeat an account number or a name. IBANs are masked
in answers, logs and events.

**10. How did you test this, and what does each kind of test prove?**
Unit tests on H2 and with mocks for the rules: IBAN checksums, cut-off times, fingerprints, problem bodies,
the breaker against a programmable fake server. Integration tests with Testcontainers on real PostgreSQL and
Kafka for everything about concurrency and messaging, because only a real database shows real locking;
these release threads together with a barrier and count outcomes. A contract test checks that every metric
the alerts and dashboard use is really published. JaCoCo merges both kinds; the build fails under 80 %
line coverage. The final build ran 432 tests, 0 failures, in under two minutes; the payments service alone has 209 unit and 24 integration tests at 95.2 % line coverage.

## 5. Three modifications to try later

1. **Virtual threads in the breaker experiment.** Set `spring.threads.virtual.enabled: true`, run
   `breaker-experiment.ps1` with the breaker off and watch where the cascade moves: no thread pool runs dry,
   so look at the database connection pool (`hikaricp_connections_pending`), memory and core banking's own
   load. Then add a Resilience4j bulkhead (a cap on concurrent core banking calls) and measure again.
2. **Two instances of the service.** Run a second `payments` container behind a small proxy, rerun the load
   test and the races. Measure how much duplicate work the two catch-up jobs do (log lines per payment),
   then make the job select with `FOR UPDATE SKIP LOCKED` (as the outbox relay does) and measure again.
3. **An SLO burn-rate alert and real routing.** Define an SLO (99.5 % of submissions fast and successful
   over 30 days), replace the 5 % rule with a multi-window burn-rate alert (fast and slow windows), test it
   with promtool, and add Alertmanager with a webhook receiver (a tiny local HTTP server that prints what it
   gets), including a silence for a core banking maintenance window.

## 6. Resume bullets (measured numbers only)

- Built a Spring Boot 3 / Java 21 payments API (OAuth2 resource server with Keycloak, RFC 9457 errors,
  PostgreSQL with Flyway, Kafka through a transactional outbox) that books each payment exactly once: 50
  rounds of 16 simultaneous requests sharing one Idempotency-Key created exactly 50 payments and answered
  the 750 duplicates with 409, proven on PostgreSQL with Testcontainers; 233 tests, 95.2 % line coverage.
- Reproduced a cascading failure caused by a slow core-banking dependency (90.0 % of payments and 83.3 % of
  unrelated reads failing, 39.2 of 40 request threads busy) and removed it with timeouts, jittered retries
  and a Resilience4j circuit breaker: 0 errors, payment p95 244 ms, 3.2 threads busy, all 1,202 payments
  booked.
- Load-tested with k6 at 50 payments/s: 0 failures and p95 between 50.4 and 60.4 ms in 3 runs of 3,000
  requests. Added Micrometer metrics, a 14-panel Grafana dashboard and 2 paging Prometheus alerts backed by
  9 promtool tests that catch 10 of 10 deliberate rule mutations; a live drill fired both alerts.

### Numbers to remember

| What | Value |
|---|---|
| Tests | payments service 209 unit + 24 integration, core banking fake 28, Project 1 171: 432, 0 failures, 115 s |
| Line coverage | payments service 95.2 % (1173 of 1232), fake 100 %, Project 1 96.5 % |
| Idempotency race | 50 rounds x 16 requests, one key per round: 50 payments, 750 x 409 in progress |
| Same key, two bodies | 20 rounds x 16: 20 payments, 160 x 409 key reused, 140 x 409 in progress |
| Hot account | 80 payments from one account: 70 to 76 booked at once, 228 to 261 conflicts (4 runs), balances exact |
| Breaker off / on | payment errors 90.0 % / 0 %; read errors 83.3 % / 0 %; busy threads 39.2 / 3.2 of 40; payment p95 10,001 / 244 ms |
| Load test | 50 payments/s for 60 s: p95 60.4 / 50.4 / 53.3 ms, 0 failures in 9,002 requests |
| Outbox race | 2 relays, 300 events: 300 records on Kafka, 0 duplicates |
| End of day | 250 waiting payments marked in 3 chunk commits, 309 to 325 ms |
| Alerts | 9 promtool tests, 10 of 10 mutants caught; drill: stuck 12 min 17 s, failing 5 min 6 s |
| First payment after a start | 2.5 to 3.0 s (token keys + cold JVM); the next calls 4 to 71 ms in the same smoke run |
| Core banking outage | accepted as 202, booked 32 s after recovery (30 s lease + one 2 s job run) |
| Logs | 0 full IBANs in 20,502 + 9,846 lines |
