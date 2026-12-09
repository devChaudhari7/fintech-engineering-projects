# p02 · Payments API (Spring Boot 3, Java 21)

A payments service built on the Project 1 ledger core. It accepts a simplified pacs.008-style credit transfer
over REST with an OAuth2 token, validates it, asks a (fake) core banking system about the debtor account,
books it in a PostgreSQL ledger exactly once, and tells the rest of the bank through Kafka. Then it measures
itself: a load test, the B03 cascading failure reproduced and prevented, concurrency races, and a live drill
of its two 3 a.m. alerts. Project 2 of a practice series; every account, name and IBAN in it is synthetic.

## The problem

A payment instruction must end in exactly one of two ways: **refused with a precise reason, or booked
exactly once**. That must stay true when:

- the client times out and sends the same payment again, or sends two copies at the same instant;
- two payments debit the same account at the same moment;
- the input is wrong: a mistyped IBAN, an invalid BIC, an amount with too many decimals, an unsupported
  currency; or it is right but arrives after the 16:00 cut-off, and must move to the next business day;
- core banking is slow or down. In the B03 incident a slow core banking system took the whole service down
  with it, including requests that never needed core banking;
- other systems (reporting, fraud, notifications) must learn about payments without the API waiting for them;
- an engineer woken at 3 a.m. must see at a glance whether customers can pay and whether money is moving.

## Architecture

```mermaid
flowchart LR
    C["Client<br/>scripts, k6"] -- "first: a token<br/>(client credentials)" --> KC["Keycloak<br/>OAuth2 issuer"]
    C -- "then: POST /payments<br/>Bearer token + Idempotency-Key" --> API
    subgraph PS["payments-service (Spring Boot, :8080 API, :9091 management)"]
        API["api<br/>JWT check, validation,<br/>RFC 9457 problems"] --> SVC["PaymentService<br/>T1, core banking, T2"]
        SVC --> BOOK["Booking<br/>Project 1 ledger core"]
        JOB["CatchUpJob<br/>every 2 s"] --> SVC
        RELAY["OutboxRelay<br/>every 500 ms"]
        LIS["PaymentCreatedListener<br/>daily totals"]
        MET["BacklogMetrics<br/>every 10 s"]
    end
    SVC -- "debtor account status?<br/>timeouts, retry, breaker" --> CB["core-banking-fake<br/>configurable delay<br/>and failure rate"]
    SVC --> DB[("PostgreSQL<br/>payments, ledger, keys,<br/>outbox, totals, batch")]
    BOOK --> DB
    RELAY -- "reads the outbox" --> DB
    RELAY -- "PaymentCreated" --> K[["Kafka<br/>payments.payment-created"]]
    K --> LIS
    LIS --> DB
    LIS -. "unreadable message" .-> DLT[["Kafka<br/>...payment-created.DLT"]]
    MET --> DB
    EOD["eod job<br/>same jar, profile eod"] --> DB
    P["Prometheus<br/>2 alert rules"] -- "scrape every 5 s" --> PS
    P -- "scrape" --> CB
    G["Grafana<br/>14 panels"] --> P
```

One payment, from the request to the answer:

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant A as API
    participant S as PaymentService
    participant DB as PostgreSQL
    participant CB as Core banking
    C->>A: POST /payments, Bearer token, Idempotency-Key k1
    A->>A: check the token: signature, issuer, audience, expiry, scope payments:write
    A->>A: validate the body: IBAN mod-97, BIC, currency and its decimals, dates, cut-off
    A->>S: submit(client, k1, instruction)
    S->>DB: T1: INSERT key k1, payment RECEIVED, PaymentCreated into the outbox
    alt k1 was already used
        DB-->>S: duplicate key (the primary key decides who owns k1)
        S-->>C: the stored answer again, or 409 (in progress, or key used for another payment)
    else k1 is ours
        S->>CB: debtor account status? (2 s timeout, 2 attempts, circuit breaker)
        alt no answer: timeout, 5xx, or breaker open
            S->>DB: T2: store the answer 202 with k1
            S-->>C: 202 RECEIVED (the catch-up job asks again later)
        else account blocked, closed or not held here
            S->>DB: T2: REJECTED with an ISO 20022 reason, store 422 with k1
            S-->>C: 422 problem: AC06, AC04 or AC01
        else open, execution date later (after 16:00, or future-dated)
            S->>DB: T2: VALIDATED, store 202 with k1
            S-->>C: 202 VALIDATED (booked on its execution date)
        else open, due today
            S->>DB: T2: lock the payment, debit and credit (@Version), 2 ledger entries, BOOKED, store 201
            S-->>C: 201 BOOKED (or 422 AM04 if the funds are short)
        end
    end
```

Core banking is asked **between** the two transactions, so a slow answer never holds a database connection.
The answer is stored in the same transaction as the booking, so the ledger and the stored answer can never
disagree.

| Package or module | What it does |
|---|---|
| `api` | controller, request and response records, field and cross-field validation, RFC 9457 problems, correlation-id filter, 401/403 as problems |
| `validation` | IBAN (mod-97), BIC, TARGET2 business calendar, cut-off (16:00 Europe/Paris moves a payment to the next business day) |
| `idempotency` | the key table (the primary key decides races), request fingerprint (SHA-256), stored answers, 30 s lease |
| `processing` | `PaymentService` (T1, core banking, T2), `Booking` (Project 1 accounts, optimistic locking), `CatchUpJob`, ISO 20022 reject reasons |
| `domain` | JPA entities and repositories: accounts (`@Version`), ledger entries (immutable), payments |
| `corebanking` | HTTP client: connect and answer timeouts, retry with jitter, Resilience4j circuit breaker, metrics |
| `events` | outbox writer (same transaction as the payment), outbox relay to Kafka (`FOR UPDATE SKIP LOCKED`), topics |
| `reporting` | Kafka consumer: daily totals per date and currency, de-duplication by event id, dead-letter topic |
| `eod` | Spring Batch end-of-day job and its command-line runner (exit codes 0, 3, 1) |
| `monitoring` | backlog gauges read from the database every 10 s, never during a scrape |
| `config` | JWT security, clock, strict JSON, typed properties, synthetic demo accounts, scheduling |
| `core-banking-fake` (module) | the fake core banking: account statuses, delay, jitter and failure rate set by `PUT /admin/chaos` |
| `../p01-ledger-core` (module) | Project 1's `Money`, `Account` and `LedgerEntry`: the rules for moving money, used as a library |

The plain-language walkthrough, the reasons behind every decision, a glossary and interview practice are in
[STUDY_GUIDE.md](STUDY_GUIDE.md).

## Stack

| | Version | Used for |
|---|---|---|
| Java | 21 | records, switch with arrow labels, text blocks |
| Spring Boot | 3.5.16 | Web (Tomcat), Validation, Data JPA (Hibernate 6.6), Actuator, Security as an OAuth2 resource server |
| Flyway | 11.7.2 | schema migrations V1 to V4, the same files on H2 and PostgreSQL |
| PostgreSQL | 17 (Docker) | the database; H2 in PostgreSQL mode for the fast unit tests |
| Keycloak | 26.8.2 (Docker) | the OAuth2 token issuer; realm, clients and scopes imported from `infra/keycloak` |
| Resilience4j | 2.4.0 | circuit breaker and retry around core banking |
| Spring Kafka, Apache Kafka | 3.3.16, 4.1.1 (Docker, KRaft) | outbox relay, reporting consumer, dead-letter topic |
| Spring Batch | 5.2.6 | the end-of-day job |
| Micrometer, Prometheus, Grafana | 1.15.12, 3.16.0, 13.3.3 | metrics, alert rules, dashboard |
| k6 | 2.4.0 (Docker) | load test and breaker experiment |
| JUnit 5, Mockito, AssertJ, Awaitility | managed by Spring Boot | tests |
| Testcontainers | 1.21.4 | real PostgreSQL and Kafka in the integration tests |
| JaCoCo | 0.8.16 | coverage of unit and integration tests together, 80 % line gate per module |
| Maven | tested with 3.10.0 | build |

## Setup and run

Needs JDK 21, Maven and Docker Desktop, running: the integration tests start PostgreSQL and Kafka
containers. From the repository root:

```powershell
cd p02-payments-api
```

**1. Setup.** Creates your `.env` from the template if you have none (local-only passwords; git ignores
`.env`), then builds Project 1 and both services, runs every test and fails if line coverage drops below
80 % in any module:

```powershell
if (!(Test-Path .env)) { Copy-Item .env.example .env }; mvn -B clean verify
```

**2. Run.** Builds the images of the two services with the multi-stage `Dockerfile` (Maven runs inside
Docker; added in Project 3), then starts PostgreSQL, Keycloak, Kafka, the core banking fake, the payments
service, Prometheus and Grafana:

```powershell
docker compose up -d --build
```

Then take the guided tour. It asks Keycloak for tokens and walks through the success and error cases, an
outage of core banking, the events, the end-of-day job and the monitoring; it exits 1 if any answer is not
the expected one:

```powershell
.\scripts\smoke.ps1
```

An excerpt of a real run (79 s in all; the first call after a start includes fetching Keycloak's keys and a
cold JVM):

```text
== Submit and read a payment
[ok ] POST /payments (201 booked, or 202 after the 16:00 cut-off) -> 201 (2791 ms)
      status=BOOKED executionDate=2026-12-09 Location=/payments/18dbbb17-69ba-4163-8bfc-6b578609c02c
[ok ] GET it as another client (not its payment)                 -> 404 (43 ms)
[ok ] GET it as the owner                                        -> 200 (21 ms)

== Idempotency
[ok ] POST again with the same key and body: the stored answer   -> 201 (42 ms)
      Idempotent-Replayed=true  same paymentId=True  same body=True
[ok ] POST again with the same key and another amount            -> 409 (13 ms)
      code=PAY-409-KEY-REUSED

== Rejections carry ISO 20022 reason codes
[ok ] POST from an account core banking has blocked              -> 422 (71 ms)
      statusReason=AC06: debtor account is blocked
...
== Core banking outage: the payment waits, then the catch-up job finishes it
[ok ] PUT core banking chaos: every call fails (503)             -> 200 (2124 ms)
[ok ] POST while core banking is down: accepted, not checked yet -> 202 (399 ms)
      status=RECEIVED
[ok ] PUT core banking chaos: healthy again                      -> 200 (5 ms)
[ok ] GET it again until the catch-up job has moved it on        -> 200 (8 ms)
[ok ] status=BOOKED after 32 s (expected BOOKED)
...
== Events: every payment above wrote a PaymentCreated event into the outbox, in its own transaction
[ok ] outbox: 6423 event(s), 0 not sent yet; the daily totals count 6423 payment(s)
...
== Observability: Prometheus scrapes both services and evaluates the alert rules; Grafana shows them
[ok ] Prometheus scrapes core-banking   up
[ok ] Prometheus scrapes payments       up
[ok ] alert rule PaymentSubmissionsFailing loaded, now inactive
[ok ] alert rule PaymentsStuck             loaded, now inactive
[ok ] Grafana dashboard 'Payments service', 14 panels, no login needed: http://localhost:3000/d/payments

All calls returned the expected status.
```

## Usage

### Addresses

Every port is bound to 127.0.0.1: nothing is reachable from another machine.

| What | Where |
|---|---|
| Payments API | http://localhost:8080: `POST /payments`, `GET /payments/{id}` |
| Health and metrics | http://localhost:9091/actuator/health, http://localhost:9091/actuator/prometheus |
| Grafana | http://localhost:3000, dashboard "Payments service" (no login needed to view) |
| Prometheus | http://localhost:9090, alerts at http://localhost:9090/alerts |
| Keycloak | http://localhost:8180, user `admin`, password `KEYCLOAK_ADMIN_PASSWORD` from `.env` |
| Core banking fake | http://localhost:8099: `GET /core/accounts/{iban}/status`, `PUT /admin/chaos` |
| Kafka | localhost:19092 |
| PostgreSQL | localhost:15432, database and user `payments` |

### Make a payment

The scripts' helpers do the HTTP work (Windows PowerShell 5.1 mangles quotes passed to `curl.exe`):

```powershell
. .\scripts\common.ps1
$secrets = Read-DotEnv
$token = Get-AccessToken 'payments-client' $secrets['PAYMENTS_CLIENT_SECRET']
$body = @'
{
  "debtor":   { "name": "Alice Martin", "iban": "FR76 9999 9000 0100 0000 0000 115", "bic": "LEDGFRPPXXX" },
  "creditor": { "name": "Bob Schmidt",  "iban": "DE59999999990000001001",           "bic": "TESTDEFFXXX" },
  "instructedAmount": { "value": "125.50", "currency": "EUR" },
  "remittanceInformation": "Invoice 2026-0042"
}
'@
$r = Invoke-Api POST "$ApiUrl/payments" -Token $token -Json $body -Headers @{ 'Idempotency-Key' = 'invoice-2026-0042' }
$r.Status; $r.Body
```

Real answers (ids, times and correlation ids differ on every run). The first call books the payment:

```text
HTTP 201   Location: /payments/391d5d86-2175-4cd3-b204-0964f232483e
{
  "paymentId": "391d5d86-2175-4cd3-b204-0964f232483e",
  "status": "BOOKED",
  "instructedAmount": { "value": "125.50", "currency": "EUR" },
  "debtorIban": "FR76****0115",
  "creditorIban": "DE59****1001",
  "requestedExecutionDate": "2026-12-09",
  "executionDate": "2026-12-09",
  "createdAt": "2026-12-09T12:19:52.658042Z",
  "updatedAt": "2026-12-09T12:19:52.709400324Z"
}
```

Run the same lines again: the answer is the same 201 with the same body, plus the header
`Idempotent-Replayed: true`, and no second payment exists. The same key with another amount:

```text
HTTP 409   Content-Type: application/problem+json
{
  "type": "https://example.com/problems/idempotency-key-reused",
  "title": "Idempotency-Key already used for a different request",
  "status": 409,
  "detail": "This Idempotency-Key was already used for a different payment. Use a new key for a new payment.",
  "instance": "/payments",
  "code": "PAY-409-KEY-REUSED",
  "correlationId": "752dc6c2-8cf5-4850-93aa-f67de1203cf4"
}
```

A wrong IBAN check digit (`FR7699999000010000000000125`) and three decimals for EUR, both reported at once:

```text
HTTP 400   Content-Type: application/problem+json
{
  "type": "https://example.com/problems/validation-error",
  "title": "Request validation failed",
  "status": 400,
  "detail": "2 fields are invalid.",
  "instance": "/payments",
  "code": "PAY-400-VALIDATION",
  "errors": [
    { "pointer": "#/debtor/iban", "detail": "IBAN check digits do not match (mod-97 check failed)" },
    { "pointer": "#/instructedAmount/value", "detail": "EUR allows at most 2 decimal place(s), got 10.001" }
  ],
  "correlationId": "051c5daa-c005-4bf2-8361-75b75be019e1"
}
```

From the demo account that core banking reports as blocked (`FR7699999000010000000003801`). The payment
exists (rejected), so the problem names it and the answer carries its `Location`:

```text
HTTP 422   Location: /payments/163b4a24-9bb2-49ce-bc7e-c16c692b957d
{
  "type": "https://example.com/problems/payment-rejected",
  "title": "Payment rejected",
  "status": 422,
  "detail": "The payment was rejected: AC06: debtor account is blocked.",
  "instance": "/payments/163b4a24-9bb2-49ce-bc7e-c16c692b957d",
  "code": "PAY-422-REJECTED",
  "paymentId": "163b4a24-9bb2-49ce-bc7e-c16c692b957d",
  "statusReason": "AC06: debtor account is blocked",
  "correlationId": "54563b94-d8f9-49c6-992b-44745216945e"
}
```

The amount is a JSON **string**: a JSON number would pass through binary floating point in many clients.
`requestedExecutionDate` (`YYYY-MM-DD`) is optional and defaults to today.

### Answers

| HTTP | When |
|---|---|
| 201, `BOOKED` | core banking says the debtor account is open and the execution date is today: booked during the request |
| 202, `VALIDATED` | accepted for a later date: received after the 16:00 cut-off, or future-dated; booked on that date. Also when its accounts stayed busy through 8 booking attempts: the catch-up job books it |
| 202, `RECEIVED` | core banking gave no answer (timeout, error, breaker open). The catch-up job finishes the payment later |
| 400 | `PAY-400-VALIDATION` (with an `errors` list of JSON pointers), `PAY-400-MALFORMED-BODY`, `PAY-400-IDEMPOTENCY-KEY` |
| 401, 403 | `PAY-401-UNAUTHENTICATED` (no or bad token), `PAY-403-FORBIDDEN` (token without the needed scope) |
| 404 | `PAY-404-PAYMENT-NOT-FOUND`: unknown id, or another client's payment |
| 409 | `PAY-409-KEY-REUSED` (same key, different payment), `PAY-409-IN-PROGRESS` (same key still running; `Retry-After: 1`) |
| 422 | `PAY-422-REJECTED` with `statusReason`: AC01 not held here, AC04 closed, AC06 blocked, AM03 currency, AM04 funds |
| 500 | `PAY-500-INTERNAL`: a bug. The answer carries the correlation id; the details are only in the log |

Every problem has `type`, `title`, `status`, `detail`, `instance`, `code` and `correlationId`. The same correlation id
is in the `X-Correlation-Id` response header and in every log line written for that request, including
the catch-up job's lines when it finishes the payment minutes later.

### Scripts

| Command | What it shows |
|---|---|
| `.\scripts\smoke.ps1` | the guided tour above |
| `.\scripts\load-test.ps1` | k6: 20 s warm-up at 10/s, then 60 s at 50 payments/s; latency seen by k6 and by the service, payment statuses afterwards. Writes `results\load-test.md` |
| `.\scripts\breaker-experiment.ps1` | the B03 incident: core banking answers in 3 s; the same load with the breaker off, then on. About 6 minutes. Writes `results\breaker-experiment.md` |
| `.\scripts\alert-drill.ps1` | makes both alerts fire on the running stack, then repairs the faults. About 20 minutes. Writes `results\alert-drill.md` |
| `.\scripts\test-alerts.ps1` | promtool: Prometheus config valid and 9 alert tests pass, in seconds, without the stack. `-Mutations` also breaks the rules 10 ways and checks that a test fails each time |
| `docker compose --profile tools run --rm eod` | the end-of-day job for today (Paris), or for `PAYMENTS_EOD_BUSINESS_DATE`. Exit code 0 closed, 3 closed with payments still waiting, 1 failed |
| `python infra/grafana/make_dashboard.py` | regenerates the Grafana dashboard JSON; then `docker compose restart grafana` |

`results\` is git-ignored: each run writes fresh files there.

## Measured results

All numbers below come from runs on one Windows laptop, every container on the same machine.

### Tests and coverage: `mvn -B clean verify`

| Module | Unit tests | Integration tests | Line coverage | Branch coverage |
|---|---|---|---|---|
| p01-ledger-core (Project 1) | 171 | | 96.5 % (530 of 549) | 90.7 % (165 of 182) |
| core-banking-fake | 28 | | 100 % (85 of 85) | 91.3 % (42 of 46) |
| payments-service | 209 | 24, on PostgreSQL 17 and Kafka 4.1 (Testcontainers) | 95.2 % (1173 of 1232) | 83.8 % (326 of 389) |

432 tests, 0 failures, `BUILD SUCCESS` in 115 s (Maven's own total: 1 min 51 s), with the Maven repository
already downloaded and Docker Desktop running. Coverage counts unit and integration tests together; every
module's coverage gate passed.

### Races, on PostgreSQL (integration tests)

The race and messaging tests print one `RESULT` line each. From the run above:

```text
RESULT idempotency race: 50 rounds x 16 concurrent requests with one key -> 50 payments; answers: 50 x 201 created, 0 x 201 replayed, 750 x 409 in progress, 0 unexpected
RESULT idempotency race, two bodies: 20 rounds x 16 requests (half one payment, half another) -> 20 payments; answers: 20 created, 0 replayed, 140 in progress, 160 x 409 key reused
RESULT optimistic locking: 80 concurrent payments from one account -> 76 booked, 4 left VALIDATED, 228 version conflicts caught and retried, balances exact
RESULT catch-up race: 8 workers advanced one waiting payment at once -> booked once, 2 ledger entries, debtor debited once
RESULT outbox relay race: 2 relays, 300 events -> relay A sent 200, relay B sent 100; on Kafka 300 records for 300 events (0 duplicates); daily totals count 300
RESULT duplicate delivery: event a4c1c2fd-0db3-48c3-95fc-77b8b677609e on Kafka 2 times, counted 1 time(s), duplicates ignored 1
RESULT dead letter: unreadable message (offset 96 of payments.payment-created) moved to payments.payment-created.DLT, cause com.fasterxml.jackson.core.JsonParseException; the valid event behind it on the same partition was counted
RESULT end of day on PostgreSQL: 250 waiting payments marked in 3 chunk commits (chunk size 100), exit status COMPLETED_WITH_UNPROCESSED, 325 ms
RESULT metrics contract: the alert rules and the dashboard use 17 metric names, the service publishes all of them
```

The idempotency lines are the same in every run. The optimistic-locking line varies with thread timing: in
the four runs recorded during the build, 70 to 76 of the 80 payments were booked at once and 228 to 261
conflicts were retried; the balances were exact every time, and the catch-up job books the payments left
VALIDATED.

### Load test: `scripts\load-test.ps1`

60 s at 50 payments/s after a 20 s warm-up at 10/s. Each payment is a new EUR 1.00 transfer from one of
35 demo accounts with its own Idempotency-Key, so this measures the full path: token check, validation, T1,
the core banking call, T2 with the booking. k6 runs inside the Compose network.

| Run | Requests | Failed | Median | p90 | **p95** | p99 | Max | Payments booked (both phases) |
|---|---|---|---|---|---|---|---|---|
| 20261209-171956 | 3001 | 0 | 45.2 ms | 53.9 ms | **60.4 ms** | 425.9 ms | 921.1 ms | 3202 of 3202 |
| 20261209-172405 | 3001 | 0 | 42.6 ms | 49.6 ms | **50.4 ms** | 57.4 ms | 100.5 ms | 3202 of 3202 |
| 20261209-175005, after a restart | 3000 | 0 | 44.7 ms | 51.5 ms | **53.3 ms** | 59.0 ms | 89.8 ms | 3201 of 3201 |

No request was dropped by k6 in any run. The service's own view of the same minutes (Prometheus): at most 3
of the 40 request threads busy, at most 3 payments waiting (backlog gauge, read every 10 s), 0 conflicts
(the payments come from 35 different accounts), and 26.9 to 27.2 ms per core banking call on average. So
more than half of the typical 43 to 45 ms is the dependency (the fake answers in 20 to 30 ms).

- The first run's tail (p99 425.9 ms, max 921.1 ms) did not come back in the next two runs, including the
  one right after a restart. Its cause was not investigated.
- The service's own p95, estimated from its latency buckets, said 86.2, 49.9 and 82.6 ms for the same
  minutes. The real p95 is close to the 50 ms bucket boundary, and `histogram_quantile` spreads the
  requests of the 50 to 100 ms bucket evenly across it. Buckets are right for "slower than 1 s" (the alert);
  exact percentiles come from k6.

### The B03 incident, reproduced and then prevented: `scripts\breaker-experiment.ps1`

Chapter B03 investigates a log in which core banking stopped answering. Each request waited 5 s, retried,
waited 5 s more, and held a database connection the whole time; the pool ran dry and requests that never
needed core banking failed too. This service already calls core banking outside any transaction, so the
resource that runs dry here is the other shared pool: the 40 request threads. The shape of the incident is
the same.

Setup: core banking answers in 3,000 ms (our client gives up after 2 s and retries once), 20 payments/s
plus 5 reads/s for 60 s per mode, k6 waits up to 10 s per request. Measured 2026-12-09:

| Measure | Breaker off | Breaker on |
|---|---|---|
| POST /payments: errors (no answer within 10 s, or 5xx) | 1081 of 1201 (90.0 %) | 0 of 1201 (0.0 %) |
| POST /payments: p95 / median | 10,001 / 10,000 ms | 244 / 16 ms |
| GET /payments/{id}, which never calls core banking: errors | 250 of 300 (83.3 %) | 0 of 301 (0.0 %) |
| GET /payments/{id}: p95 / median | 10,001 / 10,000 ms | 13 / 6 ms |
| Busy request threads (of 40): average / median / max | 39.2 / 40 / 40 | 3.2 / 1 / 40 |
| Calls that reached core banking (of which timed out) | 1928 (1345) | 104 (58) |
| Calls refused at once by the open breaker | n/a | 2121 |
| Payments created although their caller saw an error | 1081 | 0 |
| Payments of the run booked in the end | 1202 of 1202 | 1202 of 1202 |

Without the breaker, every request thread waits on core banking, and reads queue behind them. With it, as
soon as half of the recent calls (the last 20, at least 10) failed or took 1 s or more, the breaker opens:
calls are refused at once, without touching the network, the payment is stored as RECEIVED and answered 202,
and every 10 s three trial calls check whether core banking is back. The maximum of 40 busy threads with
the breaker on came in the first seconds, before the breaker had seen enough calls to open. No payment was
lost in either mode: the catch-up job booked every waiting payment after the load (43 s after it ended
without the breaker, 75 s with it).

The breaker-off mode shows a second danger: 1081 payments were **created although their callers saw an
error**. A client that retries such a payment with a new key would pay twice; with the same Idempotency-Key
it gets the stored answer instead.

### Alerts

- `scripts\test-alerts.ps1`: the Prometheus configuration is valid and the 9 promtool tests of the two alert
  rules pass.
- `scripts\test-alerts.ps1 -Mutations`: 10 deliberate breakages of the rules (a threshold, the
  three-failures guard, the 5xx filter, the latency bucket, `or vector(0)`, the `up` check, both `for`
  durations, the stuck threshold, `max` turned into `sum`); the tests caught **10 of 10**, each one by the
  test written for it.
- `scripts\alert-drill.ps1`, on the running stack, 2026-12-09:

```text
Drill 1: core banking fails every call while one payment waits      (mm:ss since the fault)
00:02  core banking fails every call (chaos failureRate 1.0)
00:06  payment 203ee8d5-0898-4c2d-bff6-22e0db26b8fd accepted: 202, status RECEIVED
10:22  PaymentsStuck pending
12:23  PaymentsStuck firing. The oldest payment still waiting for core banking or booking was received 12m 6s ago.
12:25  core banking healthy again
12:27  payment 203ee8d5-0898-4c2d-bff6-22e0db26b8fd now BOOKED (moved on by the catch-up job)
12:42  PaymentsStuck inactive

Drill 2: the payments service is stopped
00:01  payments service stopped (docker compose stop payments)
00:06  PaymentSubmissionsFailing pending
05:07  PaymentSubmissionsFailing firing. Prometheus cannot reach payments:9091: the payments service is down or hung.
05:08  payments service started again
05:27  payments service ready
05:32  PaymentSubmissionsFailing inactive
```

PaymentsStuck paged 12 min 17 s after the payment arrived: 10 minutes of age, 2 minutes of `for`, plus up
to 10 s for the backlog gauge, 5 s between rule evaluations and 5 s between the drill's checks. It resolved 17 s after core banking
recovered. PaymentSubmissionsFailing paged 5 min 6 s after the service stopped (the first failed scrape,
then `for: 5m`) and resolved 5 s after the service was ready again. Each `for` delays the page on purpose:
it is the price of not waking anyone for a blip.

### Logs

Everything both services logged from 11:43 to 12:21 UTC on 2026-12-09, a window that includes the three
load tests, the alert drill and the final smoke run, scanned by a script for IBANs in both forms (compact
and in groups of four), access tokens, and every secret value in `.env`:

| Log | Lines | Full IBANs | Masked IBANs | Access tokens | Secrets |
|---|---|---|---|---|---|
| payments-service | 20,502 | 0 | 19,252 | 0 | 0 |
| core-banking-fake | 9,846 | 0 | 9,807 | 0 | 0 |

19,713 of the 20,502 payments-service lines carry a correlation id. The other 789 belong to no request:
start-up, Kafka client messages, and the catch-up job's summary of each run ("looked at N waiting
payment(s)").

### Limitations

- **One laptop.** All containers share one machine and k6 runs next to them, with no network in between.
  The numbers compare designs (breaker on or off); they are not a capacity plan.
- **The fake core banking** answers in 20 to 30 ms and fails only when told to. Real systems have uneven
  latency, maintenance windows and partial failures.
- **The load test** spreads payments over 35 debtor accounts, so it saw no locking conflicts. The hot-account
  case (80 payments from one account at once) is measured separately by an integration test.
- **Latency measured by the service** starts when a request thread picks the request up: time spent queued
  for a thread is invisible to it, and only k6's numbers include it. Its p95 is also an estimate:
  `histogram_quantile` interpolates inside fixed buckets (here 50 to 100 ms).
- **Alerts reach nobody.** There is no Alertmanager: Prometheus evaluates the rules and shows them; routing
  to a pager, silences during core banking's maintenance windows and an SLO burn-rate alert for very low
  traffic are production work.
- **Security is for a laptop:** Keycloak in development mode, plain HTTP, secrets in `.env`. The full IBAN
  travels in the URL path to core banking; paths often end up in access logs, so a real API would send it
  in a body or use an internal account id.
- **Simplified banking rules:** one TARGET2 calendar for every currency, national check digits not verified,
  routing by "is the creditor IBAN held here" instead of BIC reachability, clearing accounts that start at 0.
- **One instance.** With several instances each catch-up job would scan the same rows: still correct (row
  locks), but duplicate work that ShedLock or `SKIP LOCKED` would avoid. Kafka is a single broker with
  replication factor 1.

## Runbook

Both alerts have severity `page` and link here. Prometheus shows them at http://localhost:9090/alerts; the
dashboard is http://localhost:3000/d/payments. First rule: **capture evidence before you restart anything**
(the dashboard's time range, `docker compose logs --since 30m payments > incident.log`), because a restart
destroys it.

### PaymentSubmissionsFailing: customers cannot submit payments

**Means:** for 5 minutes, more than 5 % of `POST /payments` answers were 5xx or slower than 1 s (and at
least 3 in the last 5 minutes, so one slow request at night does not page), **or** Prometheus could not
scrape the service for 5 minutes. 4xx answers do not count: they are the client's mistake. Neither do 202
answers given while core banking is down: the payment is safe and waits.

**First checks**

1. The description says *"Prometheus cannot reach ..."*: the service is down or hung.
   `docker compose ps payments`, then `docker compose logs --tail 200 payments`, then
   http://localhost:9091/actuator/health. Look for an `OutOfMemoryError`, a failed start (database or
   Keycloak unreachable), or a container that keeps restarting.
2. Otherwise, the dashboard's row *Can customers pay?*. **Request threads busy** near 40 means saturation:
   requests are waiting on something slow (the B03 shape). Check the *Core banking* row: if core banking is
   slow and the breaker is not opening, look for `core banking circuit breaker is DISABLED` in the log; it
   must be on outside experiments.
3. Mostly 500s: `docker compose logs payments | Select-String '"level":"ERROR"'`. Each error line carries
   the correlation id the client received in its problem answer. Database errors point to PostgreSQL:
   `docker compose logs --tail 100 postgres`.

**Fix and confirm:** repair the cause (start the service, free the database, reset core banking's chaos
settings), then watch the failing ratio go back under 5 %. The alert resolves on the next evaluation after
the condition is false. Payments answered 202 in the meantime are finished by the catch-up job: nothing to
replay by hand.

### PaymentsStuck: payments are not being booked

**Means:** the oldest payment that should be moving (RECEIVED, or VALIDATED and due today) was received more
than 10 minutes ago, for 2 minutes in a row. Customers were told "accepted" (202) and the money has not
moved.

**First checks**

1. The dashboard's row *Is the money moving?*: how many payments wait, and how old the oldest is.
2. The *Core banking* row. Breaker open or calls failing: core banking is down, and the payments wait by
   design. Escalate to the core banking team; nothing to fix here. When it answers again the catch-up job
   moves every waiting payment on within seconds (it takes payments untouched for 30 s, every 2 s).
3. Core banking healthy, payments still waiting: search the log for `catch-up could not advance payment`
   (the job logs each failing payment and carries on) and `accounts still busy` (a very hot account).
4. List the waiting payments, oldest first, and follow one of them by its correlation id:

```powershell
docker compose exec postgres psql -U payments -d payments -c "select id, status, execution_date, created_at, correlation_id from payment where status = 'RECEIVED' or (status = 'VALIDATED' and execution_date <= (now() at time zone 'Europe/Paris')::date) order by created_at limit 20"
docker compose logs payments | Select-String '<correlation id>'
```

**Fix and confirm:** never book by hand; remove the cause and let the catch-up job finish the payments, then
watch *Payments waiting* fall to 0. The alert resolves when the oldest waiting payment is younger than 10
minutes. Payments still waiting at the end of the day are listed by the end-of-day job, which then exits 3.

## Main design decisions

The study guide explains each one; the short version:

- **The database decides every race.** The idempotency key is a primary key: of two simultaneous requests
  with one key, exactly one INSERT succeeds, even across servers. Payments are locked with
  `SELECT ... FOR UPDATE` before they move on, and accounts carry a `@Version` for optimistic locking.
- **Two short transactions with the remote call between them.** A slow core banking holds a request thread,
  never a database connection; the answer is stored in the same transaction as the booking.
- **"No answer" is not "no".** A timeout or an open breaker leaves the payment RECEIVED and answers 202; the
  catch-up job asks again. Only a real answer (blocked, closed, unknown) rejects a payment.
- **Retry inside the breaker, with jitter, and never retry a refusal.** Each attempt counts towards opening
  the breaker; when it is open, retrying would only wait longer.
- **Transactional outbox instead of sending to Kafka in the request.** PostgreSQL and Kafka share no
  transaction; the event row is written with the payment, and the relay publishes it later, at least once.
  The consumer therefore de-duplicates by event id.
- **Alerts on symptoms, not causes.** Page when customers cannot pay or money does not move. An open breaker
  is a cause: it is on the dashboard, not on the pager. Each alert rule is unit-tested and mutation-tested.
- **Privacy by default.** IBANs are masked in answers, logs and events (`FR76****0115`); an error never repeats
  an IBAN, a BIC, a name or the remittance text, only what the client must fix (a currency, the decimals).

## Project layout

```text
p02-payments-api/
├── pom.xml                          Maven reactor: ../p01-ledger-core, core-banking-fake, payments-service
├── Dockerfile                       multi-stage image for both services (Project 3), plus its .dockerignore
├── docker-compose.yml               the stack, plus the eod and k6 tools (profile "tools")
├── .env.example                     local-only passwords; copy to .env
├── core-banking-fake/               the fake core banking (Spring Boot, virtual threads)
├── payments-service/
│   ├── src/main/java/com/example/payments/
│   │   ├── api/  validation/  idempotency/  processing/  domain/
│   │   ├── corebanking/  events/  reporting/  eod/  monitoring/  config/
│   ├── src/main/resources/
│   │   ├── application.yml          every setting, with the reason for its value
│   │   └── db/migration/            V1 accounts and ledger, V2 payments and keys, V3 outbox and reporting, V4 batch
│   └── src/test/java/...            *Test: unit tests (H2, mocks); *IT: integration tests (Testcontainers)
├── infra/
│   ├── keycloak/payments-realm.json realm, two clients, scopes payments:read and payments:write
│   ├── prometheus/                  prometheus.yml, alerts.yml, alerts.test.yml (promtool tests)
│   └── grafana/                     data source and dashboard provisioning, make_dashboard.py, dashboard JSON
├── load/                            k6 scripts: payments-load.js, breaker-experiment.js
├── scripts/                         smoke, load test, breaker experiment, alert drill, alert tests, helpers
└── results/                         (git-ignored) reports written by the scripts
```
