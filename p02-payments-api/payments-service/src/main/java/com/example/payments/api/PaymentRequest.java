package com.example.payments.api;

import com.example.ledger.model.Money;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import com.example.payments.validation.ValidBic;
import com.example.payments.validation.ValidIban;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/**
 * The body of {@code POST /payments}: a simplified ISO 20022 pacs.008 credit transfer.
 * <pre>
 * {
 *   "debtor":   { "name": "Alice Martin", "iban": "FR7699999000010000000000115", "bic": "LEDGFRPPXXX" },
 *   "creditor": { "name": "Bob Schmidt",  "iban": "DE59999999990000001001",      "bic": "TESTDEFFXXX" },
 *   "instructedAmount": { "value": "125.50", "currency": "EUR" },
 *   "remittanceInformation": "Invoice 2026-0042",
 *   "requestedExecutionDate": "2026-12-10"
 * }
 * </pre>
 * The annotations check each field on its own (format, length, required). {@link PaymentRules} then
 * checks the rules that need configuration, the clock or two fields at once. Spring runs all of them
 * before the controller method starts, and the client gets every problem in one response.
 */
@PaymentRules
public record PaymentRequest(
        @NotNull @Valid Party debtor,
        @NotNull @Valid Party creditor,
        @NotNull @Valid InstructedAmount instructedAmount,
        @Size(max = 140) @Pattern(regexp = NO_CONTROL_CHARACTERS, message = NO_CONTROL_CHARACTERS_MESSAGE)
        String remittanceInformation,
        LocalDate requestedExecutionDate) {

    /** Control characters (line breaks, tabs, NUL ...) have no place in a name, and could forge log lines. */
    static final String NO_CONTROL_CHARACTERS = "[^\\p{Cc}]*";
    static final String NO_CONTROL_CHARACTERS_MESSAGE = "must not contain control characters such as line breaks";

    /** Digits, optionally a dot and 1 to 3 decimals. No sign, no exponent, no thousands separator. */
    static final String AMOUNT_FORMAT = "[0-9]{1,18}(\\.[0-9]{1,3})?";

    public record Party(
            @NotBlank @Size(max = 140) @Pattern(regexp = NO_CONTROL_CHARACTERS, message = NO_CONTROL_CHARACTERS_MESSAGE)
            String name,
            @NotNull @ValidIban String iban,
            @NotNull @ValidBic String bic) {
    }

    public record InstructedAmount(
            @NotNull @Pattern(regexp = AMOUNT_FORMAT,
                    message = "must be a JSON string holding a decimal number, such as \"125.50\"")
            String value,
            @NotNull @Pattern(regexp = "[A-Z]{3}", message = "must be a 3-letter ISO 4217 code such as EUR")
            String currency) {
    }

    /** Only called after validation passed, so every conversion below succeeds. */
    public PaymentInstruction toInstruction() {
        String remittance = remittanceInformation == null || remittanceInformation.isBlank()
                ? null : remittanceInformation.strip();
        return new PaymentInstruction(
                party(debtor),
                party(creditor),
                Money.of(instructedAmount.value(), instructedAmount.currency()),
                remittance,
                requestedExecutionDate);
    }

    private static PaymentInstruction.Party party(Party p) {
        return new PaymentInstruction.Party(p.name(), Iban.parse(p.iban()), new Bic(p.bic()));
    }
}
