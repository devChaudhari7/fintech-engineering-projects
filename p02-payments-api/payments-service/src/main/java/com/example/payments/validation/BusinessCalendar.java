package com.example.payments.validation;

import java.time.DayOfWeek;
import java.time.LocalDate;

/**
 * Which days payments are executed: Monday to Friday, except the TARGET2 closing days.
 *
 * <p>TARGET2 is the euro area's payment system run by the central banks. It closes on six days a year:
 * 1 January, Good Friday, Easter Monday, 1 May, 25 and 26 December. Easter moves every year, so it is
 * computed (below) rather than listed.
 *
 * <p>One calendar for every currency is a simplification: a real bank keeps a calendar per currency
 * (US holidays for USD, UK bank holidays for GBP ...). See the README's limitations.
 */
public final class BusinessCalendar {

    public boolean isBusinessDay(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY && !isTarget2ClosingDay(date);
    }

    public LocalDate nextBusinessDayOnOrAfter(LocalDate date) {
        LocalDate candidate = date;
        while (!isBusinessDay(candidate)) {
            candidate = candidate.plusDays(1);
        }
        return candidate;
    }

    static boolean isTarget2ClosingDay(LocalDate date) {
        int month = date.getMonthValue();
        int day = date.getDayOfMonth();
        if ((month == 1 && day == 1) || (month == 5 && day == 1) || (month == 12 && (day == 25 || day == 26))) {
            return true;
        }
        LocalDate easter = easterSunday(date.getYear());
        return date.equals(easter.minusDays(2)) || date.equals(easter.plusDays(1));
    }

    /**
     * Easter Sunday in the Gregorian calendar, by the "anonymous Gregorian algorithm" (Meeus/Jones/Butcher):
     * pure integer arithmetic on the year, valid for any year after 1582. The single-letter names are the
     * ones the published algorithm uses; the tests check it against known dates.
     */
    static LocalDate easterSunday(int year) {
        int a = year % 19;
        int b = year / 100;
        int c = year % 100;
        int d = b / 4;
        int e = b % 4;
        int f = (b + 8) / 25;
        int g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4;
        int k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31;
        int day = (h + l - 7 * m + 114) % 31 + 1;
        return LocalDate.of(year, month, day);
    }
}
