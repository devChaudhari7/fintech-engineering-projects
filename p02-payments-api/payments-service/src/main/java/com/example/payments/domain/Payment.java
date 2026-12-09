package com.example.payments.domain;

import com.example.ledger.model.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * A payment as stored in the {@code payment} table (JPA entity).
 *
 * <p>Unlike the Project 1 records, an entity is mutable: JPA loads a row into an object, the code changes
 * its fields, and JPA writes the changes back when the transaction commits. The state changes are kept
 * in a few methods ({@link #markValidated}, {@link #markBooked}, {@link #reject}) that refuse moves the
 * life cycle in {@link PaymentStatus} does not allow.
 */
@Entity
@Table(name = "payment")
public class Payment {

    @Id
    private UUID id;

    @Column(name = "client_id", nullable = false, updatable = false)
    private String clientId;

    // Stored as text ("BOOKED"), never as the enum's position: adding a value must not change old rows.
    // @JdbcTypeCode(VARCHAR) keeps Hibernate from expecting a database ENUM type (it does on H2).
    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private PaymentStatus status;

    @Column(name = "status_reason", length = 64)
    private String statusReason;

    @Column(name = "debtor_name", nullable = false, updatable = false)
    private String debtorName;

    @Column(name = "debtor_iban", nullable = false, updatable = false)
    private String debtorIban;

    @Column(name = "debtor_bic", nullable = false, updatable = false)
    private String debtorBic;

    @Column(name = "creditor_name", nullable = false, updatable = false)
    private String creditorName;

    @Column(name = "creditor_iban", nullable = false, updatable = false)
    private String creditorIban;

    @Column(name = "creditor_bic", nullable = false, updatable = false)
    private String creditorBic;

    @Column(nullable = false, updatable = false, precision = 21, scale = 3)
    private BigDecimal amount;

    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(name = "remittance_information", updatable = false)
    private String remittanceInformation;

    @Column(name = "requested_execution_date", nullable = false, updatable = false)
    private LocalDate requestedExecutionDate;

    @Column(name = "execution_date", nullable = false, updatable = false)
    private LocalDate executionDate;

    @Column(name = "correlation_id", updatable = false)
    private String correlationId;

    /**
     * Optimistic locking. Every UPDATE Hibernate sends ends with "WHERE id = ? AND version = ?" and adds
     * one to the version. If another transaction changed the row in between, no row matches, and
     * Hibernate throws instead of silently overwriting that change (a "lost update").
     */
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** For JPA only: it creates the object empty, then fills the fields from the row. */
    protected Payment() {
    }

    public static Payment received(UUID id, String clientId, PaymentInstruction instruction,
                                   LocalDate requestedExecutionDate, LocalDate executionDate,
                                   String correlationId, Instant now) {
        Payment p = new Payment();
        p.id = Objects.requireNonNull(id, "id must not be null");
        p.clientId = Objects.requireNonNull(clientId, "clientId must not be null");
        p.status = PaymentStatus.RECEIVED;
        p.debtorName = instruction.debtor().name();
        p.debtorIban = instruction.debtor().iban().value();
        p.debtorBic = instruction.debtor().bic().value();
        p.creditorName = instruction.creditor().name();
        p.creditorIban = instruction.creditor().iban().value();
        p.creditorBic = instruction.creditor().bic().value();
        p.amount = instruction.amount().amount();
        p.currency = instruction.amount().currency().getCurrencyCode();
        p.remittanceInformation = instruction.remittanceInformation();
        p.requestedExecutionDate = Objects.requireNonNull(requestedExecutionDate, "requested date must not be null");
        p.executionDate = Objects.requireNonNull(executionDate, "execution date must not be null");
        p.correlationId = correlationId;
        p.createdAt = now;
        p.updatedAt = now;
        return p;
    }

    /** Core banking confirmed the debtor account is open. */
    public void markValidated(Instant now) {
        requireStatus(PaymentStatus.RECEIVED, "validate");
        status = PaymentStatus.VALIDATED;
        updatedAt = now;
    }

    /** The ledger entries were written. */
    public void markBooked(Instant now) {
        requireStatus(PaymentStatus.VALIDATED, "book");
        status = PaymentStatus.BOOKED;
        updatedAt = now;
    }

    public void reject(String reason, Instant now) {
        if (status.isFinal()) {
            throw new IllegalStateException("payment " + id + " is already " + status + " and cannot be rejected");
        }
        status = PaymentStatus.REJECTED;
        statusReason = Objects.requireNonNull(reason, "reason must not be null");
        updatedAt = now;
    }

    private void requireStatus(PaymentStatus expected, String action) {
        if (status != expected) {
            throw new IllegalStateException("cannot " + action + " payment " + id + ": it is " + status
                    + ", expected " + expected);
        }
    }

    /**
     * The amount as Project 1 Money. The column has 3 decimal places for every currency, so it reads
     * back "10.500" for EUR; setScale with UNNECESSARY drops the extra zero and would throw rather than
     * round if a digit were ever lost.
     */
    public Money money() {
        java.util.Currency c = Money.currency(currency);
        return new Money(amount.setScale(c.getDefaultFractionDigits(), RoundingMode.UNNECESSARY), c);
    }

    public UUID getId() {
        return id;
    }

    public String getClientId() {
        return clientId;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getStatusReason() {
        return statusReason;
    }

    public String getDebtorName() {
        return debtorName;
    }

    public String getDebtorIban() {
        return debtorIban;
    }

    public String getDebtorBic() {
        return debtorBic;
    }

    public String getCreditorName() {
        return creditorName;
    }

    public String getCreditorIban() {
        return creditorIban;
    }

    public String getCreditorBic() {
        return creditorBic;
    }

    public String getCurrency() {
        return currency;
    }

    public String getRemittanceInformation() {
        return remittanceInformation;
    }

    public LocalDate getRequestedExecutionDate() {
        return requestedExecutionDate;
    }

    public LocalDate getExecutionDate() {
        return executionDate;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public Long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
