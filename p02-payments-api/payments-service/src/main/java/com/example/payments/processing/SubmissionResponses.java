package com.example.payments.processing;

import com.example.payments.api.PaymentResponse;
import com.example.payments.api.Problem;
import com.example.payments.domain.Payment;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

import java.net.URI;

/**
 * Turns a payment into the HTTP answer to its POST. It lives in the service layer (not in the
 * controller) because the answer is stored with the idempotency key in the same transaction that books
 * the payment: the stored answer and the ledger can never disagree.
 */
@Component
public class SubmissionResponses {

    private final ObjectMapper json;

    /** Spring's own ObjectMapper: dates as ISO text and problem details flat, exactly like other responses. */
    public SubmissionResponses(ObjectMapper json) {
        this.json = json;
    }

    public SubmissionResult render(Payment payment) {
        return switch (payment.getStatus()) {
            case BOOKED -> result(201, payment, PaymentResponse.from(payment));
            // Accepted, not booked yet: it waits for its execution date or for core banking.
            case RECEIVED, VALIDATED -> result(202, payment, PaymentResponse.from(payment));
            case REJECTED -> result(422, payment, rejection(payment));
        };
    }

    /** A rejection is a problem detail, but one about a payment that exists: it carries its id and URI. */
    private static ProblemDetail rejection(Payment payment) {
        ProblemDetail problem = Problem.PAYMENT_REJECTED.toProblemDetail(
                "The payment was rejected: " + payment.getStatusReason() + ".");
        problem.setInstance(URI.create("/payments/" + payment.getId()));
        problem.setProperty("paymentId", payment.getId());
        problem.setProperty("statusReason", payment.getStatusReason());
        problem.setProperty("correlationId", payment.getCorrelationId());
        return problem;
    }

    private SubmissionResult result(int status, Payment payment, Object body) {
        try {
            return new SubmissionResult(status, payment.getId(), json.writeValueAsString(body), false);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not write the response for payment " + payment.getId(), e);
        }
    }
}
