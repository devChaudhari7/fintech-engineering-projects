package com.example.payments.api;

import com.example.ledger.model.Money;
import com.example.payments.config.PaymentsProperties;
import com.example.payments.validation.Iban;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules behind {@link PaymentRules}:
 * <ul>
 *   <li>the currency is on the supported list (from configuration);</li>
 *   <li>the amount is greater than zero and has no more decimals than the currency allows (EUR 2,
 *       JPY 0). Project 1's {@link Money} already enforces the decimals, so it is reused, not rewritten;</li>
 *   <li>debtor and creditor are different accounts;</li>
 *   <li>the requested execution date is not in the past and at most N days ahead (bank time zone).</li>
 * </ul>
 * Spring creates this validator through its bean factory, so it can receive the configuration and the
 * {@link Clock} through its constructor like any other bean.
 *
 * <p>Each rule reports on the field it concerns ("instructedAmount.currency"), and only when that field
 * passed its own format check, so the client never gets two messages about the same mistake.
 */
public class PaymentRulesValidator implements ConstraintValidator<PaymentRules, PaymentRequest> {

    private static final Pattern AMOUNT = Pattern.compile(PaymentRequest.AMOUNT_FORMAT);
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    private final Set<String> supportedCurrencies;
    private final ZoneId zone;
    private final int maxDaysAhead;
    private final Clock clock;

    public PaymentRulesValidator(PaymentsProperties properties, Clock clock) {
        this.supportedCurrencies = new LinkedHashSet<>(properties.supportedCurrencies());
        this.zone = properties.execution().zone();
        this.maxDaysAhead = properties.execution().maxDaysAhead();
        this.clock = clock;
    }

    private record Violation(String message, String... path) {
    }

    @Override
    public boolean isValid(PaymentRequest request, ConstraintValidatorContext context) {
        if (request == null) {
            return true;
        }
        List<Violation> violations = new ArrayList<>();
        checkAmount(request.instructedAmount(), violations);
        checkDifferentAccounts(request, violations);
        checkExecutionDate(request.requestedExecutionDate(), violations);
        if (violations.isEmpty()) {
            return true;
        }
        context.disableDefaultConstraintViolation();
        for (Violation v : violations) {
            var builder = context.buildConstraintViolationWithTemplate(escape(v.message()));
            var node = builder.addPropertyNode(v.path()[0]);
            for (int i = 1; i < v.path().length; i++) {
                node = node.addPropertyNode(v.path()[i]);
            }
            node.addConstraintViolation();
        }
        return false;
    }

    private void checkAmount(PaymentRequest.InstructedAmount amount, List<Violation> violations) {
        if (amount == null || amount.currency() == null || !CURRENCY.matcher(amount.currency()).matches()) {
            return;
        }
        if (!supportedCurrencies.contains(amount.currency())) {
            violations.add(new Violation("currency " + amount.currency() + " is not supported; supported: "
                    + String.join(", ", supportedCurrencies), "instructedAmount", "currency"));
            return;
        }
        if (amount.value() == null || !AMOUNT.matcher(amount.value()).matches()) {
            return;
        }
        try {
            Money money = Money.of(amount.value(), amount.currency());
            if (!money.isPositive()) {
                violations.add(new Violation("must be greater than 0", "instructedAmount", "value"));
            }
        } catch (IllegalArgumentException e) {
            // Money's own message, for example "JPY allows at most 0 decimal place(s), got 100.5".
            violations.add(new Violation(e.getMessage(), "instructedAmount", "value"));
        }
    }

    private void checkDifferentAccounts(PaymentRequest request, List<Violation> violations) {
        if (request.debtor() == null || request.creditor() == null
                || request.debtor().iban() == null || request.creditor().iban() == null) {
            return;
        }
        String debtor = Iban.compact(request.debtor().iban());
        if (Iban.problemWith(debtor) == null && debtor.equals(Iban.compact(request.creditor().iban()))) {
            violations.add(new Violation("must be a different account from the debtor's", "creditor", "iban"));
        }
    }

    private void checkExecutionDate(LocalDate requested, List<Violation> violations) {
        if (requested == null) {
            return; // optional: "as soon as possible"
        }
        LocalDate today = clock.instant().atZone(zone).toLocalDate();
        if (requested.isBefore(today)) {
            violations.add(new Violation("must not be in the past (today is " + today + " in " + zone + ")",
                    "requestedExecutionDate"));
        } else if (requested.isAfter(today.plusDays(maxDaysAhead))) {
            violations.add(new Violation("must be at most " + maxDaysAhead + " days ahead (latest "
                    + today.plusDays(maxDaysAhead) + ")", "requestedExecutionDate"));
        }
    }

    /** Message templates treat { } $ \ as syntax; our messages are plain text. */
    private static String escape(String text) {
        return text.replaceAll("([{}$\\\\])", "\\\\$1");
    }
}
