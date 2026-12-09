package com.example.payments.idempotency;

import com.example.payments.domain.PaymentInstruction;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * SHA-256 of what a request means, so "the same body" is judged on meaning, not bytes: field order,
 * spaces in an IBAN or "125.5" versus "125.50" do not make a different payment. It is computed from the
 * already validated and normalised PaymentInstruction, never from the raw JSON.
 */
public final class RequestFingerprint {

    /** ASCII "unit separator". Validation refuses control characters in every field, so none contains it. */
    private static final String SEPARATOR = String.valueOf((char) 0x1F);

    private RequestFingerprint() {
    }

    public static String of(PaymentInstruction p) {
        String canonical = String.join(SEPARATOR,
                p.debtor().name(), p.debtor().iban().value(), p.debtor().bic().value(),
                p.creditor().name(), p.creditor().iban().value(), p.creditor().bic().value(),
                p.amount().currency().getCurrencyCode(), p.amount().amount().toPlainString(),
                Objects.toString(p.remittanceInformation(), ""),
                Objects.toString(p.requestedExecutionDate(), ""));
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java runtime ships SHA-256", e);
        }
    }
}
