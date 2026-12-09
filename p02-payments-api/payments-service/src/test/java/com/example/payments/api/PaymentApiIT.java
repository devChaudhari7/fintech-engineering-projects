package com.example.payments.api;

import com.example.payments.config.DemoData;
import com.example.payments.support.AbstractIntegrationIT;
import com.example.payments.support.TestData;
import com.example.payments.support.TestIssuer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.example.payments.support.TestData.validRequest;
import static com.example.payments.support.TestData.with;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The whole service over real HTTP on PostgreSQL: Tomcat, token checks, JSON, transactions. The races send
 * 16 requests with one Idempotency-Key at the same instant (a CyclicBarrier releases the 16 threads
 * together) and check that exactly one payment exists afterwards, round after round.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("demo")
class PaymentApiIT extends AbstractIntegrationIT {

    static final int CONCURRENT = 16;

    @LocalServerPort
    int port;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    ObjectMapper json;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final String token = TestIssuer.shared().token(TestIssuer.WRITER, TestIssuer.READ_WRITE);

    @Test
    void aPaymentBetweenTwoCustomersIsBookedAndCanBeReadBack() throws Exception {
        String debtor = DemoData.frenchIban(5);
        String creditor = DemoData.frenchIban(6);
        BigDecimal debtorBefore = balance(debtor);
        BigDecimal creditorBefore = balance(creditor);

        HttpResponse<String> created = post(body(debtor, creditor, "125.50"), UUID.randomUUID().toString());

        assertThat(created.statusCode()).isEqualTo(201);
        String location = created.headers().firstValue("Location").orElseThrow();
        HttpResponse<String> read = http.send(HttpRequest.newBuilder(uri(location))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(json.readTree(read.body()).path("status").asText()).isEqualTo("BOOKED");
        assertThat(balance(debtor)).isEqualByComparingTo(debtorBefore.subtract(new BigDecimal("125.50")));
        assertThat(balance(creditor)).isEqualByComparingTo(creditorBefore.add(new BigDecimal("125.50")));
    }

    @Test
    void aPaymentLargerThanTheBalanceIs422WithReasonAM04() throws Exception {
        HttpResponse<String> rejected = post(body(DemoData.frenchIban(37), TestData.CREDITOR_IBAN, "50.01"),
                UUID.randomUUID().toString());

        assertThat(rejected.statusCode()).isEqualTo(422);
        assertThat(rejected.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/problem+json");
        JsonNode problem = json.readTree(rejected.body());
        assertThat(problem.path("statusReason").asText()).isEqualTo("AM04: insufficient funds");
        assertThat(rejected.headers().firstValue("Location")).hasValue("/payments/" + problem.path("paymentId").asText());
    }

    @Test
    void sixteenRequestsRacingWithOneKeyCreateExactlyOnePayment() throws Exception {
        int rounds = 50;
        String debtor = DemoData.frenchIban(7);
        int paymentsBefore = paymentsFrom(debtor);
        Tally total = new Tally();
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT);
        try {
            for (int round = 1; round <= rounds; round++) {
                String body = body(debtor, TestData.CREDITOR_IBAN, "1.00");
                Tally tally = tally(race(pool, "race-" + UUID.randomUUID(), Collections.nCopies(CONCURRENT, body)));
                assertThat(tally.unexpected).as("round %d", round).isEmpty();
                assertThat(tally.created).as("round %d: answers that created the payment", round).isEqualTo(1);
                assertThat(tally.paymentIds).as("round %d: every answer names the same payment", round).hasSize(1);
                assertThat(entriesOf(tally.paymentIds.iterator().next())).isEqualTo(2);
                total.add(tally);
            }
        } finally {
            pool.shutdownNow();
        }
        int created = paymentsFrom(debtor) - paymentsBefore;
        assertThat(created).isEqualTo(rounds);
        System.out.printf("RESULT idempotency race: %d rounds x %d concurrent requests with one key -> %d payments; "
                        + "answers: %d x 201 created, %d x 201 replayed, %d x 409 in progress, %d unexpected%n",
                rounds, CONCURRENT, created, total.created, total.replayed, total.inProgress, total.unexpected.size());
    }

    @Test
    void racingRequestsWithOneKeyForTwoDifferentPaymentsCreateOnlyOne() throws Exception {
        int rounds = 20;
        String debtor = DemoData.frenchIban(8);
        int paymentsBefore = paymentsFrom(debtor);
        Tally total = new Tally();
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT);
        try {
            for (int round = 1; round <= rounds; round++) {
                List<String> bodies = new ArrayList<>();
                for (int i = 0; i < CONCURRENT; i++) {
                    bodies.add(body(debtor, TestData.CREDITOR_IBAN, i % 2 == 0 ? "1.00" : "2.00"));
                }
                Tally tally = tally(race(pool, "race2-" + UUID.randomUUID(), bodies));
                assertThat(tally.unexpected).as("round %d", round).isEmpty();
                assertThat(tally.created).as("round %d", round).isEqualTo(1);
                assertThat(tally.keyReused).as("round %d: requests for the other payment", round)
                        .isEqualTo(CONCURRENT / 2);
                total.add(tally);
            }
        } finally {
            pool.shutdownNow();
        }
        int created = paymentsFrom(debtor) - paymentsBefore;
        assertThat(created).isEqualTo(rounds);
        System.out.printf("RESULT idempotency race, two bodies: %d rounds x %d requests (half one payment, half "
                        + "another) -> %d payments; answers: %d created, %d replayed, %d in progress, %d x 409 key reused%n",
                rounds, CONCURRENT, created, total.created, total.replayed, total.inProgress, total.keyReused);
    }

    // ---------------------------------------------------------------- helpers

    private List<HttpResponse<String>> race(ExecutorService pool, String key, List<String> bodies) throws Exception {
        CyclicBarrier start = new CyclicBarrier(bodies.size());
        List<Future<HttpResponse<String>>> calls = new ArrayList<>();
        for (String body : bodies) {
            calls.add(pool.submit(() -> {
                start.await(); // each thread waits here until all are ready, then all send at once
                return post(body, key);
            }));
        }
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> call : calls) {
            responses.add(call.get(60, TimeUnit.SECONDS));
        }
        return responses;
    }

    private Tally tally(List<HttpResponse<String>> responses) throws Exception {
        Tally t = new Tally();
        for (HttpResponse<String> r : responses) {
            JsonNode body = json.readTree(r.body());
            boolean replayed = r.headers().firstValue(PaymentController.IDEMPOTENT_REPLAYED_HEADER).isPresent();
            String code = body.path("code").asText();
            if (r.statusCode() == 201 && !replayed) {
                t.created++;
                t.paymentIds.add(body.path("paymentId").asText());
            } else if (r.statusCode() == 201) {
                t.replayed++;
                t.paymentIds.add(body.path("paymentId").asText());
            } else if (r.statusCode() == 409 && code.equals("PAY-409-IN-PROGRESS")) {
                t.inProgress++;
                t.paymentIds.add(body.path("paymentId").asText());
            } else if (r.statusCode() == 409 && code.equals("PAY-409-KEY-REUSED")) {
                t.keyReused++;
            } else {
                t.unexpected.add(r.statusCode() + " " + r.body());
            }
        }
        return t;
    }

    /** What one round (or all rounds) answered. */
    private static final class Tally {
        int created;
        int replayed;
        int inProgress;
        int keyReused;
        final Set<String> paymentIds = new HashSet<>();
        final List<String> unexpected = new ArrayList<>();

        void add(Tally other) {
            created += other.created;
            replayed += other.replayed;
            inProgress += other.inProgress;
            keyReused += other.keyReused;
            unexpected.addAll(other.unexpected);
        }
    }

    private HttpResponse<String> post(String body, String key) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/payments"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header(PaymentController.IDEMPOTENCY_KEY_HEADER, key)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static String body(String debtor, String creditor, String amount) {
        // An account of our own bank gets our BIC; the German test IBAN keeps the German one.
        String creditorBic = creditor.startsWith("FR") ? TestData.DEBTOR_BIC : TestData.CREDITOR_BIC;
        return with(with(with(with(validRequest(), "debtor.iban", debtor), "creditor.iban", creditor),
                "creditor.bic", creditorBic), "instructedAmount.value", amount).toString();
    }

    private BigDecimal balance(String accountNumber) {
        return jdbc.queryForObject("SELECT balance FROM account WHERE account_number = ?", BigDecimal.class,
                accountNumber);
    }

    private int paymentsFrom(String debtorIban) {
        return jdbc.queryForObject("SELECT count(*) FROM payment WHERE debtor_iban = ?", Integer.class, debtorIban);
    }

    private int entriesOf(String paymentId) {
        return jdbc.queryForObject("SELECT count(*) FROM ledger_entry WHERE reference = ?", Integer.class, paymentId);
    }
}
