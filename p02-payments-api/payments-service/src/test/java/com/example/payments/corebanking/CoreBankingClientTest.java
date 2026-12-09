package com.example.payments.corebanking;

import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.support.StubCoreBanking;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The client against a stub HTTP server, with the production logic and short test timings: 300 ms to
 * answer, 10 ms back-off, breaker open for 300 ms. No Spring.
 */
class CoreBankingClientTest {

    private StubCoreBanking stub;
    private SimpleMeterRegistry meters;

    @BeforeEach
    void start() {
        stub = StubCoreBanking.start();
        meters = new SimpleMeterRegistry();
    }

    @AfterEach
    void stop() {
        stub.close();
        MDC.clear();
    }

    @Test
    void readsTheAccountStatus() {
        stub.status("FR01", "BLOCKED").status("FR02", "CLOSED").status("FR03", "UNKNOWN");
        CoreBankingClient client = client(true);

        assertThat(client.accountStatus("FR00")).isEqualTo(AccountStatus.OPEN);
        assertThat(client.accountStatus("FR01")).isEqualTo(AccountStatus.BLOCKED);
        assertThat(client.accountStatus("FR02")).isEqualTo(AccountStatus.CLOSED);
        assertThat(client.accountStatus("FR03")).isEqualTo(AccountStatus.UNKNOWN);
        assertThat(stub.calls()).isEqualTo(4);
    }

    @Test
    void oneFailureIsRetried() {
        stub.failNext(1);

        assertThat(client(true).accountStatus("FR00")).isEqualTo(AccountStatus.OPEN);
        assertThat(stub.calls()).isEqualTo(2);
    }

    @Test
    void twoFailuresMeanNoAnswer() {
        stub.failNext(2);

        assertThatThrownBy(() -> client(true).accountStatus("FR00"))
                .isInstanceOf(CoreBankingUnavailableException.class).hasMessageContaining("HTTP 503");
        assertThat(stub.calls()).isEqualTo(2);
    }

    @Test
    void aSlowAnswerTimesOutInsteadOfHoldingTheThread() {
        stub.delay(Duration.ofMillis(1500));
        long start = System.nanoTime();

        assertThatThrownBy(() -> client(true).accountStatus("FR00"))
                .isInstanceOf(CoreBankingUnavailableException.class).hasMessageContaining("did not answer within");
        // Two attempts of 300 ms plus the back-off: well under the stub's 1.5 s.
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1400));
    }

    @Test
    void anUnreadableAnswerIsNoAnswer() {
        stub.status("FR09", "MAYBE");

        assertThatThrownBy(() -> client(true).accountStatus("FR09"))
                .isInstanceOf(CoreBankingUnavailableException.class).hasMessageContaining("cannot read");
    }

    @Test
    void anUnreachableServiceIsNoAnswer() {
        CoreBankingClient client = client(true);
        stub.close();

        assertThatThrownBy(() -> client.accountStatus("FR00"))
                .isInstanceOf(CoreBankingUnavailableException.class).hasMessageContaining("unreachable");
    }

    @Test
    void theBreakerOpensAfterRepeatedFailuresAndThenFailsFast() {
        stub.failAll(true);
        CoreBankingClient client = client(true);
        for (int i = 0; i < 5; i++) { // 5 checks x 2 attempts = 10 recorded failures, the breaker's minimum
            assertThatThrownBy(() -> client.accountStatus("FR00")).isInstanceOf(CoreBankingUnavailableException.class);
        }
        assertThat(client.breakerState()).hasValue(CircuitBreaker.State.OPEN);
        int callsSoFar = stub.calls();

        assertThatThrownBy(() -> client.accountStatus("FR00"))
                .isInstanceOf(CoreBankingUnavailableException.class).hasMessageContaining("circuit breaker is open");
        assertThat(stub.calls()).as("an open breaker does not call core banking").isEqualTo(callsSoFar);
        assertThat(meters.find("resilience4j.circuitbreaker.state").gauges()).isNotEmpty();
    }

    @Test
    void theBreakerClosesAgainOnceCoreBankingRecovers() throws InterruptedException {
        stub.failAll(true);
        CoreBankingClient client = client(true);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> client.accountStatus("FR00")).isInstanceOf(CoreBankingUnavailableException.class);
        }
        assertThat(client.breakerState()).hasValue(CircuitBreaker.State.OPEN);

        stub.failAll(false);
        Thread.sleep(400); // longer than the 300 ms this test's breaker stays open
        for (int i = 0; i < 3; i++) { // the three trial calls of the half-open state
            assertThat(client.accountStatus("FR00")).isEqualTo(AccountStatus.OPEN);
        }

        assertThat(client.breakerState()).hasValue(CircuitBreaker.State.CLOSED);
    }

    @Test
    void withoutTheBreakerEveryCheckKeepsCallingTheSickService() {
        stub.failAll(true);
        CoreBankingClient client = client(false);
        for (int i = 0; i < 8; i++) {
            assertThatThrownBy(() -> client.accountStatus("FR00")).isInstanceOf(CoreBankingUnavailableException.class);
        }

        assertThat(stub.calls()).isEqualTo(16);
        assertThat(client.breakerState()).isEmpty();
    }

    @Test
    void passesTheCorrelationIdOn() {
        MDC.put(CorrelationIdFilter.MDC_KEY, "corr-12345");

        client(true).accountStatus("FR00");

        assertThat(stub.correlationIds()).containsExactly("corr-12345");
    }

    @Test
    void refusesSettingsWithoutATimeout() {
        assertThatThrownBy(() -> new CoreBankingProperties(URI.create(stub.baseUrl()), Duration.ofSeconds(1),
                Duration.ZERO, 2, Duration.ofMillis(10), true, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("timeouts must be positive");
        assertThatThrownBy(() -> new CoreBankingProperties(URI.create(stub.baseUrl()), Duration.ofSeconds(1),
                Duration.ofSeconds(1), 0, Duration.ofMillis(10), true, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least 1");
    }

    private CoreBankingClient client(boolean breaker) {
        CoreBankingProperties settings = new CoreBankingProperties(URI.create(stub.baseUrl()), Duration.ofMillis(500),
                Duration.ofMillis(300), 2, Duration.ofMillis(10), breaker, Duration.ofMillis(300));
        return new CoreBankingClient(settings, new ObjectMapper(), meters);
    }
}
