package com.example.corebanking;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * {@code GET /core/accounts/{accountNumber}/status}: OPEN, BLOCKED or CLOSED, 404 if unknown.
 *
 * <p>Every call goes through {@link Chaos} first, so the fake can be slow or fail on demand. Two metrics
 * make the experiment measurable from this side: how many calls arrived (by outcome), and how many are
 * being worked on right now ("in flight").
 */
@RestController
public class AccountStatusController {

    private static final Logger log = LoggerFactory.getLogger(AccountStatusController.class);

    /** Same shape as an IBAN: refusing anything else keeps junk (and line breaks) out of the logs. */
    private static final Pattern ACCOUNT = Pattern.compile("[A-Z0-9]{5,34}");

    public enum Status { OPEN, BLOCKED, CLOSED }

    public record AccountStatus(String accountNumber, Status status) { }

    private final Chaos chaos;
    private final FakeProperties properties;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Counter answered;
    private final Counter failed;
    private final Counter unknown;

    public AccountStatusController(Chaos chaos, FakeProperties properties, MeterRegistry meters) {
        this.chaos = chaos;
        this.properties = properties;
        this.answered = outcomeCounter(meters, "answered");
        this.failed = outcomeCounter(meters, "failed");
        this.unknown = outcomeCounter(meters, "unknown");
        Gauge.builder("corebanking.requests.inflight", inFlight, AtomicInteger::get)
                .description("Account-status calls being worked on right now")
                .register(meters);
    }

    @GetMapping("/core/accounts/{accountNumber}/status")
    public ResponseEntity<?> status(@PathVariable String accountNumber) throws InterruptedException {
        if (!ACCOUNT.matcher(accountNumber).matches()) {
            return ResponseEntity.badRequest().body(ProblemDetail.forStatusAndDetail(
                    HttpStatus.BAD_REQUEST, "account number must be 5-34 upper-case letters or digits"));
        }
        inFlight.incrementAndGet();
        try {
            if (chaos.delayThenDecideFailure()) {
                failed.increment();
                log.warn("account status for {} FAILED on purpose (chaos)", masked(accountNumber));
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ProblemDetail.forStatusAndDetail(
                        HttpStatus.SERVICE_UNAVAILABLE, "core banking is temporarily unavailable"));
            }
            if (properties.unknownAccounts().contains(accountNumber)) {
                unknown.increment();
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ProblemDetail.forStatusAndDetail(
                        HttpStatus.NOT_FOUND, "no such account in core banking"));
            }
            Status status = properties.closedAccounts().contains(accountNumber) ? Status.CLOSED
                    : properties.blockedAccounts().contains(accountNumber) ? Status.BLOCKED
                    : Status.OPEN;
            answered.increment();
            log.info("account status for {} is {}", masked(accountNumber), status);
            return ResponseEntity.ok(new AccountStatus(accountNumber, status));
        } finally {
            inFlight.decrementAndGet();
        }
    }

    /** Country code and check digits, then the last four: "FR76****0115". Logs never hold a full IBAN. */
    static String masked(String accountNumber) {
        return accountNumber.substring(0, 4) + "****" + accountNumber.substring(accountNumber.length() - 4);
    }

    private static Counter outcomeCounter(MeterRegistry meters, String outcome) {
        return Counter.builder("corebanking.requests")
                .description("Account-status calls by outcome")
                .tag("outcome", outcome)
                .register(meters);
    }
}
