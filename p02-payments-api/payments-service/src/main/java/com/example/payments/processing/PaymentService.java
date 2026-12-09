package com.example.payments.processing;

import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentRepository;
import com.example.payments.validation.CutOffPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/** Accepts payment instructions and answers questions about them. */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final CutOffPolicy cutOff;
    private final Clock clock;

    public PaymentService(PaymentRepository payments, CutOffPolicy cutOff, Clock clock) {
        this.payments = payments;
        this.cutOff = cutOff;
        this.clock = clock;
    }

    /** Stores the payment as RECEIVED, with the execution date the cut-off rules give it. */
    @Transactional
    public Payment submit(String clientId, PaymentInstruction instruction) {
        Instant now = clock.instant();
        LocalDate requested = instruction.requestedExecutionDate() != null
                ? instruction.requestedExecutionDate()
                : cutOff.today(now);
        LocalDate executionDate = cutOff.executionDate(requested, now);
        Payment payment = Payment.received(UUID.randomUUID(), clientId, instruction, requested, executionDate,
                MDC.get(CorrelationIdFilter.MDC_KEY), now);
        payments.save(payment);
        // Iban.toString() is masked, so this line never holds a full account number.
        log.info("payment {} received: {} from {} to {}, execution date {}", payment.getId(), instruction.amount(),
                instruction.debtor().iban(), instruction.creditor().iban(), executionDate);
        return payment;
    }

    @Transactional(readOnly = true)
    public Optional<Payment> find(String clientId, UUID id) {
        return payments.findByIdAndClientId(id, clientId);
    }
}
