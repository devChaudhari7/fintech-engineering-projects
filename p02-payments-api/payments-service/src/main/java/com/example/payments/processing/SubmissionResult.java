package com.example.payments.processing;

import java.util.UUID;

/**
 * The HTTP answer to a POST /payments. The service renders it and stores it with the idempotency key,
 * so a retry with the same key gets exactly the same status and bytes back.
 *
 * @param status   201 booked, 202 accepted but not booked yet, 422 rejected
 * @param body     the JSON body, already rendered
 * @param replayed true when this is the stored answer to an earlier request with the same key
 */
public record SubmissionResult(int status, UUID paymentId, String body, boolean replayed) {

    /** 4xx and 5xx bodies are RFC 9457 problem details, served as application/problem+json. */
    public boolean isProblem() {
        return status >= 400;
    }
}
