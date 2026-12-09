package com.example.payments.validation;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A Business Identifier Code (ISO 9362), the "SWIFT code" of a bank: "LEDGFRPPXXX".
 *
 * <p>8 or 11 characters: 4 letters for the institution, 2 letters for its country (ISO 3166), 2 letters
 * or digits for the location, and an optional 3-character branch ("XXX" means the head office).
 */
public record Bic(String value) {

    private static final Pattern FORMAT = Pattern.compile("[A-Z]{4}([A-Z]{2})[A-Z0-9]{2}([A-Z0-9]{3})?");

    /** ISO 3166 country codes known to the JDK, plus XK (Kosovo), which SWIFT uses but ISO has not assigned. */
    private static final Set<String> COUNTRIES = countries();

    public Bic {
        String problem = problemWith(value);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
    }

    /** Why this text is not a valid BIC, or null if it is. */
    public static String problemWith(String value) {
        if (value == null) {
            return "BIC is required";
        }
        var matcher = FORMAT.matcher(value);
        if (!matcher.matches()) {
            return "BIC must be 8 or 11 characters: 4 letters, a 2-letter country code, 2 letters or digits, "
                    + "and optionally 3 more";
        }
        String country = matcher.group(1);
        if (!COUNTRIES.contains(country)) {
            return "BIC country code " + country + " is not an ISO 3166 country";
        }
        return null;
    }

    private static Set<String> countries() {
        Set<String> codes = new HashSet<>(Set.of(Locale.getISOCountries()));
        codes.add("XK");
        return Set.copyOf(codes);
    }
}
