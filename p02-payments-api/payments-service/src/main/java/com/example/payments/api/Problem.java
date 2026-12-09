package com.example.payments.api;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

import java.net.URI;

/**
 * Every error this API can return on purpose, in one place, as RFC 9457 problem details:
 * <pre>
 * {
 *   "type": "https://example.com/problems/validation-error",   identifies the kind of problem
 *   "title": "Request validation failed",                     short, the same for every occurrence
 *   "status": 400,
 *   "detail": "2 fields are invalid.",                         this occurrence
 *   "instance": "/payments",                                   where it happened
 *   "code": "PAY-400-VALIDATION",                              stable code for support runbooks and alerts
 *   "correlationId": "6f1c2e0a-...",                           to find the matching log lines
 *   "errors": [ { "pointer": "#/debtor/iban", "detail": "IBAN check digits do not match ..." } ]
 * }
 * </pre>
 * Clients branch on {@code type} or {@code code}, never on the human-readable text. The type URIs use
 * example.com as a placeholder; a real API would publish a page for each one.
 */
public enum Problem {

    VALIDATION(HttpStatus.BAD_REQUEST, "validation-error", "Request validation failed", "PAY-400-VALIDATION"),
    MALFORMED_BODY(HttpStatus.BAD_REQUEST, "malformed-body", "Request body could not be read", "PAY-400-MALFORMED-BODY"),
    IDEMPOTENCY_KEY_INVALID(HttpStatus.BAD_REQUEST, "idempotency-key-invalid",
            "Missing or invalid Idempotency-Key header", "PAY-400-IDEMPOTENCY-KEY"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "unauthenticated", "Authentication required", "PAY-401-UNAUTHENTICATED"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "insufficient-scope", "Not allowed for this client", "PAY-403-FORBIDDEN"),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "payment-not-found", "Payment not found", "PAY-404-PAYMENT-NOT-FOUND"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "idempotency-key-reused",
            "Idempotency-Key already used for a different request", "PAY-409-KEY-REUSED"),
    REQUEST_IN_PROGRESS(HttpStatus.CONFLICT, "request-in-progress",
            "A request with this Idempotency-Key is still being processed", "PAY-409-IN-PROGRESS"),
    PAYMENT_REJECTED(HttpStatus.UNPROCESSABLE_ENTITY, "payment-rejected", "Payment rejected", "PAY-422-REJECTED"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "Internal error", "PAY-500-INTERNAL");

    public static final String TYPE_BASE = "https://example.com/problems/";

    private final HttpStatus status;
    private final URI type;
    private final String title;
    private final String code;

    Problem(HttpStatus status, String slug, String title, String code) {
        this.status = status;
        this.type = URI.create(TYPE_BASE + slug);
        this.title = title;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public ProblemDetail toProblemDetail(String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(type);
        problem.setTitle(title);
        problem.setProperty("code", code);
        return problem;
    }
}
