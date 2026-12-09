package com.example.payments.api;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Thrown anywhere in the request path to end it with a given {@link Problem}; {@link ApiExceptionHandler}
 * turns it into the HTTP response.
 *
 * <p>These are expected outcomes (a payment that does not exist, a reused key), not bugs, so the
 * exception skips the stack trace: building one is the expensive part of an exception, and it would
 * only add noise to the logs.
 */
public class ApiProblemException extends RuntimeException {

    private final Problem problem;
    private final Map<String, Object> properties;
    private final HttpHeaders headers;

    public ApiProblemException(Problem problem, String detail) {
        this(problem, detail, Map.of(), new HttpHeaders());
    }

    public ApiProblemException(Problem problem, String detail, Map<String, Object> properties, HttpHeaders headers) {
        super(detail, null, false, false);
        this.problem = problem;
        this.properties = new LinkedHashMap<>(properties);
        this.headers = headers;
    }

    public Problem problem() {
        return problem;
    }

    public HttpHeaders headers() {
        return headers;
    }

    public ProblemDetail toProblemDetail() {
        ProblemDetail detail = problem.toProblemDetail(getMessage());
        properties.forEach(detail::setProperty);
        return detail;
    }
}
