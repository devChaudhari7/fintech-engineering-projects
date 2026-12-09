package com.example.payments.corebanking;

import com.example.payments.api.CorrelationIdFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedRetryMetrics;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Asks core banking whether an account may be debited. Three layers protect our request threads,
 * outermost first:
 *
 * <pre>
 *   Retry            2 attempts, about 200 ms apart (random +/- 50 %); only when there was no answer
 *   CircuitBreaker   once 10 calls are recorded: if half of the last 20 failed, or took over 1 s, stop
 *                    calling for 10 s, then let 3 test calls through
 *   Timeouts         1 s to connect, 2 s for the answer
 * </pre>
 *
 * Why the breaker matters: a timeout alone still makes every payment wait the whole budget (two 2 s
 * attempts) while core banking is sick. Enough payments, and every request thread is waiting on it, so
 * even GET /payments/{id}, which never calls core banking, queues behind them: a cascading failure.
 * With the breaker open, calls fail in microseconds, the payment waits as RECEIVED, and threads stay free.
 */
@Component
public class CoreBankingClient {

    public static final String NAME = "coreBanking";
    private static final Logger log = LoggerFactory.getLogger(CoreBankingClient.class);

    private final CoreBankingProperties settings;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final HttpClient http;
    private final Retry retry;
    private final CircuitBreaker breaker; // null when disabled

    public CoreBankingClient(CoreBankingProperties settings, ObjectMapper json, MeterRegistry meters) {
        this.settings = settings;
        this.json = json;
        this.meters = meters;
        this.http = HttpClient.newBuilder()
                .connectTimeout(settings.connectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .build();

        RetryRegistry retries = RetryRegistry.of(RetryConfig.custom()
                .maxAttempts(settings.maxAttempts())
                .intervalFunction(IntervalFunction.ofExponentialRandomBackoff(settings.retryBackoff(), 2.0, 0.5))
                .retryExceptions(CoreBankingUnavailableException.class)
                // Breaker open: core banking is known to be sick, so a retry would only add waiting.
                .ignoreExceptions(CallNotPermittedException.class)
                .build());
        this.retry = retries.retry(NAME);
        TaggedRetryMetrics.ofRetryRegistry(retries).bindTo(meters);

        if (settings.circuitBreakerEnabled()) {
            CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                    .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                    .slidingWindowSize(20)
                    .minimumNumberOfCalls(10)
                    .failureRateThreshold(50)
                    // Slow is sick too: a dependency that answers in 1.9 s never times out, yet it ties up threads.
                    .slowCallDurationThreshold(Duration.ofSeconds(1))
                    .slowCallRateThreshold(50)
                    .waitDurationInOpenState(settings.breakerOpenFor())
                    .permittedNumberOfCallsInHalfOpenState(3)
                    .recordExceptions(CoreBankingUnavailableException.class)
                    .build());
            this.breaker = breakers.circuitBreaker(NAME);
            TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);
            breaker.getEventPublisher().onStateTransition(
                    event -> log.warn("core banking circuit breaker: {}", event.getStateTransition()));
        } else {
            this.breaker = null;
            log.warn("core banking circuit breaker is DISABLED: only timeouts and retries protect the request threads");
        }
    }

    /** OPEN, BLOCKED, CLOSED or UNKNOWN. Throws CoreBankingUnavailableException when there is no answer. */
    public AccountStatus accountStatus(String accountNumber) {
        Supplier<AccountStatus> call = () -> fetch(accountNumber);
        if (breaker != null) {
            call = CircuitBreaker.decorateSupplier(breaker, call);
        }
        // Retry on the outside: each attempt passes through the breaker and is counted by it.
        call = Retry.decorateSupplier(retry, call);
        try {
            return call.get();
        } catch (CallNotPermittedException open) {
            throw new CoreBankingUnavailableException("circuit breaker is open: core banking is not called for now", open);
        }
    }

    /** The breaker's state, for health checks and tests; empty when the breaker is disabled. */
    public Optional<CircuitBreaker.State> breakerState() {
        return Optional.ofNullable(breaker).map(CircuitBreaker::getState);
    }

    private AccountStatus fetch(String accountNumber) {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        settings.baseUrl().resolve("/core/accounts/" + accountNumber + "/status"))
                .timeout(settings.readTimeout())
                .GET();
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId != null) {
            // The same id in both services' logs: one search follows the payment across the call.
            request.header(CorrelationIdFilter.HEADER, correlationId);
        }
        Timer.Sample sample = Timer.start(meters);
        String outcome = "failed";
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                outcome = "unknown_account";
                return AccountStatus.UNKNOWN;
            }
            if (response.statusCode() != 200) {
                throw new CoreBankingUnavailableException("core banking answered HTTP " + response.statusCode());
            }
            AccountStatus status = parse(response.body());
            outcome = "answered";
            return status;
        } catch (HttpTimeoutException e) {
            outcome = "timeout";
            throw new CoreBankingUnavailableException("core banking did not answer within " + settings.readTimeout(), e);
        } catch (IOException e) {
            throw new CoreBankingUnavailableException("core banking unreachable: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CoreBankingUnavailableException("interrupted while waiting for core banking", e);
        } finally {
            sample.stop(Timer.builder("payments.corebanking.requests")
                    .description("Calls to core banking, by outcome, as seen by this service")
                    .tag("outcome", outcome)
                    .publishPercentileHistogram()
                    .register(meters));
        }
    }

    private AccountStatus parse(String body) {
        try {
            return AccountStatus.valueOf(json.readTree(body).path("status").asText());
        } catch (IOException | IllegalArgumentException e) {
            throw new CoreBankingUnavailableException("core banking sent an answer we cannot read", e);
        }
    }
}
