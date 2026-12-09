package com.example.ledger.model;

import com.example.ledger.exception.CurrencyMismatchException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Objects;

/**
 * An exact amount of money in one ISO-4217 currency, for example {@code EUR 10.50}.
 *
 * <p>It is a record because money is a <b>value</b>: it never changes after construction, and two Money
 * objects with the same amount and currency are interchangeable. The record gives us final fields,
 * {@code equals}, {@code hashCode} and {@code toString} without hand-written code.
 *
 * <p>The constructor enforces every rule, so an invalid Money cannot exist anywhere in the program:
 * <ul>
 *   <li>The amount is a {@link BigDecimal}, never a {@code double}: binary floating point cannot store 0.10
 *       exactly, and the tiny errors add up over millions of postings. There is deliberately no factory
 *       method that accepts a double.</li>
 *   <li>The amount may not have more decimal places than the currency has minor units (EUR 2, JPY 0,
 *       BHD 3). We reject instead of rounding: silent rounding is how a ledger drifts away from reality.</li>
 *   <li>The scale is then normalised to exactly the minor units ({@code EUR 2.5} becomes {@code EUR 2.50}).
 *       That makes the record's {@code equals} safe, because BigDecimal.equals treats 2.5 and 2.50 as
 *       different values.</li>
 *   <li>At most {@value #MAX_DIGITS} digits in total. That also blocks hostile input such as
 *       "1E+1000000000": 13 characters that mean a one followed by a billion zeros.</li>
 *   <li>The amount is signed. In the ledger a debit (money out) is negative and a credit is positive.</li>
 * </ul>
 */
public record Money(BigDecimal amount, Currency currency) {

    /** Maximum number of digits, before and after the decimal point together. */
    public static final int MAX_DIGITS = 18;

    /** Longest text {@link #of(String, String)} will try to parse. */
    private static final int MAX_TEXT_LENGTH = 40;

    public Money {
        Objects.requireNonNull(amount, "amount must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        int minorUnits = minorUnitsOf(currency);

        // Error messages print `amount` with toString(), never toPlainString(): for hostile input
        // toString() stays short ("1E+1000000000") while toPlainString() would build a billion-digit string.
        if (amount.scale() > minorUnits) {
            throw new IllegalArgumentException("%s allows at most %d decimal place(s), got %s"
                    .formatted(currency.getCurrencyCode(), minorUnits, amount));
        }
        // precision - scale = digits before the decimal point (1234.56: precision 6, scale 2, so 4 digits).
        // Calculated as a long because a hostile scale can be close to Integer.MIN_VALUE.
        long integerDigits = (long) amount.precision() - amount.scale();
        if (integerDigits + minorUnits > MAX_DIGITS) {
            throw new IllegalArgumentException("%s amount has more than %d digits: %s"
                    .formatted(currency.getCurrencyCode(), MAX_DIGITS, amount));
        }
        // Only zeros are added here (2.5 -> 2.50). RoundingMode.UNNECESSARY makes Java throw instead of
        // rounding, so "no rounding can happen" is checked by the machine, not just believed.
        amount = amount.setScale(minorUnits, RoundingMode.UNNECESSARY);
    }

    /** {@code Money.of("10.50", "EUR")}. Parsing text is exact, unlike converting a double. */
    public static Money of(String amount, String currencyCode) {
        Objects.requireNonNull(amount, "amount must not be null");
        // A parser must bound its input: parsing a BigDecimal gets slower as the text gets longer.
        if (amount.length() > MAX_TEXT_LENGTH) {
            throw new IllegalArgumentException("amount text is longer than " + MAX_TEXT_LENGTH + " characters");
        }
        Currency currency = currency(currencyCode);
        BigDecimal value;
        try {
            value = new BigDecimal(amount);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a decimal number: '" + amount + "'", e);
        }
        return new Money(value, currency);
    }

    /** Builds an amount from minor units: {@code ofMinor(1050, EUR)} is EUR 10.50, {@code ofMinor(1050, JPY)} is JPY 1050. */
    public static Money ofMinor(long minorUnits, Currency currency) {
        Objects.requireNonNull(currency, "currency must not be null");
        return new Money(BigDecimal.valueOf(minorUnits, minorUnitsOf(currency)), currency);
    }

    public static Money zero(Currency currency) {
        return ofMinor(0, currency);
    }

    /** Looks up an ISO-4217 code such as "EUR". Codes are upper case, as in the standard; "eur" is refused. */
    public static Currency currency(String code) {
        Objects.requireNonNull(code, "currency code must not be null");
        try {
            return Currency.getInstance(code);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("not an ISO-4217 currency code: '" + code + "'", e);
        }
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(amount.add(other.amount), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(amount.subtract(other.amount), currency);
    }

    public Money negate() {
        return new Money(amount.negate(), currency);
    }

    /**
     * Multiplies by a factor such as a fee rate, keeping full precision, then rounds ONCE to the
     * currency's minor units. Rounding once, at a defined point, is what stops two systems that
     * process the same payments from disagreeing by 0.01.
     */
    public Money multiply(BigDecimal factor, RoundingMode rounding) {
        Objects.requireNonNull(factor, "factor must not be null");
        Objects.requireNonNull(rounding, "rounding must not be null");
        return new Money(amount.multiply(factor).setScale(amount.scale(), rounding), currency);
    }

    public boolean isZero() {
        return amount.signum() == 0;
    }

    public boolean isPositive() {
        return amount.signum() > 0;
    }

    public boolean isNegative() {
        return amount.signum() < 0;
    }

    /** Uses compareTo, which compares values only. (BigDecimal.equals also compares the scale.) */
    public boolean isLessThan(Money other) {
        requireSameCurrency(other);
        return amount.compareTo(other.amount) < 0;
    }

    public boolean isGreaterThan(Money other) {
        requireSameCurrency(other);
        return amount.compareTo(other.amount) > 0;
    }

    /** "EUR 10.50". toPlainString is safe here because the constructor capped the number of digits. */
    @Override
    public String toString() {
        return currency.getCurrencyCode() + " " + amount.toPlainString();
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other amount must not be null");
        if (!currency.equals(other.currency)) {
            throw new CurrencyMismatchException("cannot combine %s with %s".formatted(this, other));
        }
    }

    private static int minorUnitsOf(Currency currency) {
        int digits = currency.getDefaultFractionDigits();
        if (digits < 0) {
            // Codes such as XAU (gold) or XXX ("no currency") have no minor unit: they are not cash money.
            throw new IllegalArgumentException(
                    currency.getCurrencyCode() + " has no minor unit, so it cannot be used as money here");
        }
        return digits;
    }
}
