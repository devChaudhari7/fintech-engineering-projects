package com.example.payments.validation;

import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import static java.util.Map.entry;

/**
 * An International Bank Account Number (ISO 13616) in its electronic form: "FR7699999000010000000000115".
 *
 * <p>Three checks, cheapest first:
 * <ol>
 *   <li>Shape: two letters (country), two digits (check digits), then 11 to 30 letters or digits.</li>
 *   <li>Length: every country has one fixed IBAN length (France 27, Germany 22 ...). The table below holds
 *       the countries that use SEPA payments, from the public SWIFT IBAN registry.</li>
 *   <li>Mod-97: move the first four characters to the end, turn letters into numbers (A=10 ... Z=35),
 *       and the remainder of that huge number divided by 97 must be 1. This catches every single typo
 *       and almost every swap of two neighbouring characters.</li>
 * </ol>
 * The national check inside the account part (the French "RIB key", for example) is not verified.
 */
public record Iban(String value) {

    private static final Pattern SHAPE = Pattern.compile("[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}");

    private static final Map<String, Integer> LENGTH_BY_COUNTRY = Map.ofEntries(
            entry("AD", 24), entry("AL", 28), entry("AT", 20), entry("BE", 16), entry("BG", 22),
            entry("CH", 21), entry("CY", 28), entry("CZ", 24), entry("DE", 22), entry("DK", 18),
            entry("EE", 20), entry("ES", 24), entry("FI", 18), entry("FR", 27), entry("GB", 22),
            entry("GI", 23), entry("GR", 27), entry("HR", 21), entry("HU", 28), entry("IE", 22),
            entry("IS", 26), entry("IT", 27), entry("LI", 21), entry("LT", 20), entry("LU", 20),
            entry("LV", 21), entry("MC", 27), entry("MD", 24), entry("ME", 22), entry("MK", 19),
            entry("MT", 31), entry("NL", 18), entry("NO", 15), entry("PL", 28), entry("PT", 25),
            entry("RO", 24), entry("RS", 22), entry("SE", 24), entry("SI", 19), entry("SK", 24),
            entry("SM", 27), entry("VA", 22));

    public Iban {
        String problem = problemWith(value);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
    }

    /** Accepts the printed form, which groups characters in fours with spaces, and removes the spaces. */
    public static Iban parse(String text) {
        Objects.requireNonNull(text, "IBAN must not be null");
        return new Iban(compact(text));
    }

    public static String compact(String text) {
        return text.replace(" ", "");
    }

    /**
     * Why this text is not a valid IBAN, or null if it is. The reason never repeats the IBAN itself:
     * error messages end up in logs, and an IBAN is personal data.
     */
    public static String problemWith(String compact) {
        if (compact == null) {
            return "IBAN is required";
        }
        if (!SHAPE.matcher(compact).matches()) {
            return "IBAN must be 2 upper-case letters, 2 check digits and 11 to 30 letters or digits";
        }
        String country = compact.substring(0, 2);
        Integer expectedLength = LENGTH_BY_COUNTRY.get(country);
        if (expectedLength == null) {
            return "IBANs from country code " + country + " are not accepted";
        }
        if (compact.length() != expectedLength) {
            return "an IBAN from " + country + " has " + expectedLength + " characters, this one has " + compact.length();
        }
        if (mod97(compact) != 1) {
            return "IBAN check digits do not match (mod-97 check failed)";
        }
        return null;
    }

    /**
     * The remainder of the rearranged IBAN, read as one big number, divided by 97. The number has up to
     * 60 digits, far too big for a long, so we keep only the running remainder: (r * 10 + digit) % 97.
     */
    static int mod97(String iban) {
        String rearranged = iban.substring(4) + iban.substring(0, 4);
        int remainder = 0;
        for (int i = 0; i < rearranged.length(); i++) {
            char c = rearranged.charAt(i);
            if (c >= '0' && c <= '9') {
                remainder = (remainder * 10 + (c - '0')) % 97;
            } else {
                // A letter becomes a two-digit number (A=10 ... Z=35), so shift by two decimal places.
                remainder = (remainder * 100 + (c - 'A' + 10)) % 97;
            }
        }
        return remainder;
    }

    public String country() {
        return value.substring(0, 2);
    }

    /** "FR76****0115": country and check digits, then the last four. What the logs are allowed to show. */
    public String masked() {
        return mask(value);
    }

    /** The same masking for an IBAN held as text (for example read from the database). */
    public static String mask(String compact) {
        if (compact == null || compact.length() < 8) {
            return "****";
        }
        return compact.substring(0, 4) + "****" + compact.substring(compact.length() - 4);
    }

    /** Masked on purpose, like Project 1's AccountId: logging an Iban by accident never leaks it. */
    @Override
    public String toString() {
        return masked();
    }
}
