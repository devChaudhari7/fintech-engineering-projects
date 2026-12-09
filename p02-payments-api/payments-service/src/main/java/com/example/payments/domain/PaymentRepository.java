package com.example.payments.domain;

import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data writes the implementation at startup from the method names: findByIdAndClientId becomes
 * "select ... from payment where id = ? and client_id = ?".
 */
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    /**
     * Reads always filter by the owning client. A client asking for another client's payment gets
     * "not found", exactly as for an id that does not exist: the API never confirms that someone else's
     * payment exists (OWASP API Security #1, Broken Object Level Authorization).
     */
    Optional<Payment> findByIdAndClientId(UUID id, String clientId);

    /**
     * Reads a payment and locks its row until the transaction ends (SELECT ... FOR UPDATE). Every step
     * that moves a payment forward reads it this way, so two of them (the request and the catch-up job,
     * or the catch-up jobs of two servers) take turns: the second waits, then sees the first one's result
     * instead of booking the payment a second time.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findForUpdate(@Param("id") UUID id);

    /**
     * Payments the catch-up job should move on: still RECEIVED (core banking did not answer), or VALIDATED
     * and due today, and untouched since {@code quietSince}. Oldest first. The (status, execution_date)
     * index serves this query.
     */
    @Query("""
            select p.id from Payment p
            where p.updatedAt < :quietSince
              and (p.status = com.example.payments.domain.PaymentStatus.RECEIVED
                   or (p.status = com.example.payments.domain.PaymentStatus.VALIDATED and p.executionDate <= :today))
            order by p.createdAt""")
    List<UUID> findWaiting(@Param("today") LocalDate today, @Param("quietSince") Instant quietSince, Pageable page);
}
