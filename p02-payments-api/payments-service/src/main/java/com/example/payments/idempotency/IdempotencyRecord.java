package com.example.payments.idempotency;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of idempotency_record.
 *
 * @param requestHash    SHA-256 of what the request meant ({@link RequestFingerprint})
 * @param completed      true once the answer is stored
 * @param paymentId      the payment this key created
 * @param responseStatus the stored HTTP status, null while in progress
 * @param responseBody   the stored JSON body, null while in progress
 * @param claimedAt      when the current owner claimed the key (column created_at; a takeover renews it)
 */
public record IdempotencyRecord(String requestHash, boolean completed, UUID paymentId, Integer responseStatus,
                                String responseBody, Instant claimedAt) {
}
