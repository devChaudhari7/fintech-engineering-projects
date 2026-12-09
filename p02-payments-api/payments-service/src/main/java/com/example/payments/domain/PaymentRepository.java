package com.example.payments.domain;

import org.springframework.data.jpa.repository.JpaRepository;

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
}
