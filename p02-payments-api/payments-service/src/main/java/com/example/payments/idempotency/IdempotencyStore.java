package com.example.payments.idempotency;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/**
 * The idempotency table, in plain SQL (JdbcTemplate) rather than JPA: the race between two requests with
 * the same key is decided by one INSERT and its primary key, and here that INSERT can be read line by
 * line. Every method joins the caller's transaction, if there is one.
 */
@Repository
public class IdempotencyStore {

    private final JdbcTemplate jdbc;

    public IdempotencyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims the key for one request. If the client already used it, the primary key (client_id,
     * idempotency_key) refuses the row and this throws DuplicateKeyException. On PostgreSQL a second INSERT
     * of the same key even waits until the first transaction ends, then fails: there is no moment in which
     * both can succeed.
     */
    public void claim(String clientId, String key, String requestHash, UUID paymentId, Instant now) {
        jdbc.update("""
                INSERT INTO idempotency_record (client_id, idempotency_key, request_hash, state, payment_id, created_at)
                VALUES (?, ?, ?, 'IN_PROGRESS', ?, ?)""", clientId, key, requestHash, paymentId, utc(now));
    }

    public Optional<IdempotencyRecord> find(String clientId, String key) {
        return jdbc.query("""
                        SELECT request_hash, state, payment_id, response_status, response_body, created_at
                        FROM idempotency_record WHERE client_id = ? AND idempotency_key = ?""",
                (rs, row) -> new IdempotencyRecord(
                        rs.getString("request_hash"),
                        "COMPLETED".equals(rs.getString("state")),
                        rs.getObject("payment_id", UUID.class),
                        rs.getObject("response_status", Integer.class),
                        rs.getString("response_body"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()),
                clientId, key).stream().findFirst();
    }

    /** Stores the answer. False if the record was no longer in progress: someone else completed it first. */
    public boolean complete(String clientId, String key, int status, String body, Instant now) {
        return jdbc.update("""
                UPDATE idempotency_record
                SET state = 'COMPLETED', response_status = ?, response_body = ?, completed_at = ?
                WHERE client_id = ? AND idempotency_key = ? AND state = 'IN_PROGRESS'""",
                status, body, utc(now), clientId, key) == 1;
    }

    /**
     * Takes over a key whose request claimed it at {@code seenClaimedAt} and never finished (its process
     * died). Compare-and-set: the UPDATE matches only while created_at still holds the value we read, so
     * of several requests that try at the same moment, exactly one gets "1 row" back.
     */
    public boolean takeOver(String clientId, String key, Instant seenClaimedAt, Instant now) {
        return jdbc.update("""
                UPDATE idempotency_record SET created_at = ?
                WHERE client_id = ? AND idempotency_key = ? AND state = 'IN_PROGRESS' AND created_at = ?""",
                utc(now), clientId, key, utc(seenClaimedAt)) == 1;
    }

    /** TIMESTAMP WITH TIME ZONE columns take an OffsetDateTime; UTC avoids any dependence on the server zone. */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
