package com.example.payments.monitoring;

import com.example.payments.api.PaymentController;
import com.example.payments.config.DemoData;
import com.example.payments.support.AbstractIntegrationIT;
import com.example.payments.support.TestIssuer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.example.payments.support.TestData.validRequest;
import static com.example.payments.support.TestData.with;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The alert rules and the dashboard name metrics in plain text (infra/prometheus/alerts.yml,
 * infra/grafana/dashboards/payments.json). Rename a metric in the code and nothing fails there: the alert
 * simply never fires again, and nobody notices until the night it should have. This test reads both files,
 * collects every metric name they use, and checks that the running service publishes each one, with the
 * labels the alert and the dashboard filter on.
 *
 * <p>{@code @AutoConfigureObservability}: Spring Boot tests switch metrics export off by default (no
 * Prometheus registry, no /actuator/prometheus); this test needs the endpoint exactly as Prometheus sees it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(tracing = false)
@ActiveProfiles("demo")
class MetricsContractIT extends AbstractIntegrationIT {

    /** Tests run in the payments-service folder; infra/ is next to it. */
    static final Path INFRA = Path.of("..", "infra");
    /** Our metric families; Prometheus's own series (up, ALERTS) and recording rules (a:b:c) are not ours. */
    static final Pattern METRIC_NAME =
            Pattern.compile("\\b(?:payments|http_server_requests|resilience4j|tomcat)_[a-z0-9_]+");

    @LocalServerPort
    int port;
    @LocalManagementPort
    int managementPort;

    private final HttpClient http = HttpClient.newHttpClient();

    /** One payment through the API: it creates the POST /payments and core banking series. */
    @BeforeEach
    void submitAPayment() throws Exception {
        String body = with(with(validRequest(), "debtor.iban", DemoData.frenchIban(34)), "instructedAmount.value", "1.00")
                .toString();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/payments"))
                .header("Authorization", "Bearer " + TestIssuer.shared().token(TestIssuer.WRITER, TestIssuer.READ_WRITE))
                .header("Content-Type", "application/json")
                .header(PaymentController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        assertThat(http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(201);
    }

    @Test
    void everyMetricTheAlertsAndTheDashboardUseIsPublished() throws Exception {
        Set<String> used = new TreeSet<>();
        for (String file : List.of("prometheus/alerts.yml", "grafana/dashboards/payments.json")) {
            Matcher names = METRIC_NAME.matcher(Files.readString(INFRA.resolve(file)));
            while (names.find()) {
                used.add(names.group());
            }
        }
        Set<String> published = scrape().stream()
                .filter(line -> !line.startsWith("#"))
                .map(line -> line.split("[{ ]", 2)[0])
                .collect(Collectors.toSet());

        assertThat(used).as("metric names found in the two files").hasSizeGreaterThanOrEqualTo(15);
        assertThat(published).containsAll(used);
        System.out.printf("RESULT metrics contract: the alert rules and the dashboard use %d metric names, "
                + "the service publishes all of them%n", used.size());
    }

    @Test
    void theSeriesTheFiltersSelectExist() throws Exception {
        List<String> scrape = scrape();

        // PaymentSubmissionsFailing counts "answered within 1 s" with this exact bucket.
        assertThat(series(scrape, "http_server_requests_seconds_bucket",
                "le=\"1.0\"", "method=\"POST\"", "uri=\"/payments\"", "status=\"201\"")).isNotEmpty();
        // The dashboard's breaker panel.
        assertThat(series(scrape, "resilience4j_circuitbreaker_state", "name=\"coreBanking\"", "state=\"open\""))
                .isNotEmpty();
        assertThat(series(scrape, "resilience4j_circuitbreaker_state", "name=\"coreBanking\"", "state=\"half_open\""))
                .isNotEmpty();
        // The request threads: one series, the API's connector (http-nio-8080 in the Compose stack, http-nio-auto-1
        // here with a random port). The management port's threads are not measured, so the dashboard needs no
        // connector filter, and the panel keeps working if the API port changes.
        assertThat(series(scrape, "tomcat_threads_busy_threads", "name=\"http-nio-")).hasSize(1);
    }

    private List<String> scrape() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + managementPort + "/actuator/prometheus")).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("Prometheus needs no token on the management port").isEqualTo(200);
        return response.body().lines().toList();
    }

    /** Lines of one metric that carry all the given labels, in whatever order the registry wrote them. */
    private static List<String> series(List<String> scrape, String name, String... labels) {
        return scrape.stream()
                .filter(line -> line.startsWith(name + "{"))
                .filter(line -> List.of(labels).stream().allMatch(line::contains))
                .toList();
    }
}
