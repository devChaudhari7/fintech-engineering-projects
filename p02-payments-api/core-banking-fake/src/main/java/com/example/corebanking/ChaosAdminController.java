package com.example.corebanking;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET/PUT /admin/chaos}: read or change the delay and failure rate while the fake runs.
 *
 * <p>There is no authentication on purpose: this is a local test double, reachable only on the Docker
 * network and on 127.0.0.1. A real system's admin API would need it.
 */
@RestController
public class ChaosAdminController {

    private static final Logger log = LoggerFactory.getLogger(ChaosAdminController.class);

    private final Chaos chaos;

    public ChaosAdminController(Chaos chaos) {
        this.chaos = chaos;
    }

    @GetMapping("/admin/chaos")
    public ChaosSettings current() {
        return chaos.current();
    }

    @PutMapping("/admin/chaos")
    public ChaosSettings replace(@RequestBody ChaosSettings settings) {
        log.warn("chaos settings changed to {}", settings);
        return chaos.replace(settings);
    }

    /**
     * The checks in ChaosSettings' constructor run while Jackson reads the body, so their exception
     * arrives wrapped in "message not readable". Answer 400 with the check's own message.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail invalidSettings(HttpMessageNotReadableException e) {
        Throwable cause = e.getMostSpecificCause();
        String detail = cause instanceof IllegalArgumentException
                ? cause.getMessage()
                : "the body must be JSON like {\"delayMs\":20,\"jitterMs\":10,\"failureRate\":0.0}";
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
    }
}
