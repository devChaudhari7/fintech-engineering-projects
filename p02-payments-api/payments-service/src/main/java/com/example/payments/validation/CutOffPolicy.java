package com.example.payments.validation;

import com.example.payments.config.PaymentsProperties;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * Decides the date a payment is actually executed.
 *
 * <p>Rules, in order:
 * <ol>
 *   <li>A payment for today that arrives at or after the cut-off (16:00 in the bank's time zone) moves to
 *       tomorrow. Payment systems settle in batches at fixed times; work that arrives after the last batch
 *       of the day waits for the next one.</li>
 *   <li>If that date is not a business day, move forward to the next one (a Friday 16:30 payment executes
 *       on Monday; a 24 December 16:30 payment waits for 28 December).</li>
 * </ol>
 * Times are judged in the bank's zone, not UTC: 16:00 in Paris is 15:00 UTC in winter and 14:00 in summer.
 */
@Component
public class CutOffPolicy {

    private final BusinessCalendar calendar = new BusinessCalendar();
    private final ZoneId zone;
    private final LocalTime cutOff;

    public CutOffPolicy(PaymentsProperties properties) {
        this.zone = properties.execution().zone();
        this.cutOff = properties.execution().cutOff();
    }

    /** Today's date in the bank's time zone. */
    public LocalDate today(Instant now) {
        return now.atZone(zone).toLocalDate();
    }

    /**
     * @param requested the date the client asked for; validation has already refused dates in the past
     * @param now       when the payment arrived
     */
    public LocalDate executionDate(LocalDate requested, Instant now) {
        Objects.requireNonNull(requested, "requested date must not be null");
        ZonedDateTime local = now.atZone(zone);
        LocalDate today = local.toLocalDate();
        // Validation refused past dates already. A request validated at 23:59:59.999 can still reach this
        // line after midnight; it then simply counts as a payment for today.
        LocalDate date = requested.isBefore(today) ? today : requested;
        if (date.equals(today) && !local.toLocalTime().isBefore(cutOff)) {
            date = date.plusDays(1);
        }
        return calendar.nextBusinessDayOnOrAfter(date);
    }
}
