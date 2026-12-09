package com.example.payments.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class BusinessCalendarTest {

    private final BusinessCalendar calendar = new BusinessCalendar();

    @ParameterizedTest
    @CsvSource({"2000,2000-04-23", "2008,2008-03-23", "2024,2024-03-31", "2025,2025-04-20", "2026,2026-04-05",
            "2027,2027-03-28", "2028,2028-04-16", "2038,2038-04-25", "2285,2285-03-22"})
    void computesEasterSunday(int year, LocalDate easter) {
        assertThat(BusinessCalendar.easterSunday(year)).isEqualTo(easter);
    }

    @ParameterizedTest
    @CsvSource({"2026-01-01", "2026-04-03", "2026-04-06", "2026-05-01", "2026-12-25", "2026-12-26"})
    void knowsTheTarget2ClosingDays(LocalDate closed) {
        assertThat(BusinessCalendar.isTarget2ClosingDay(closed)).isTrue();
        assertThat(calendar.isBusinessDay(closed)).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"2026-12-09,true", "2026-12-24,true", "2026-12-31,true", "2026-04-02,true",
            "2026-12-12,false", "2026-12-13,false", "2026-04-05,false"})
    void businessDaysAreWeekdaysThatAreNotHolidays(LocalDate date, boolean expected) {
        assertThat(calendar.isBusinessDay(date)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-12-09,2026-12-09",   // Wednesday: already a business day
            "2026-12-12,2026-12-14",   // Saturday -> Monday
            "2026-12-25,2026-12-28",   // Christmas (Friday), 26th, weekend -> Monday
            "2026-04-03,2026-04-07",   // Good Friday, weekend, Easter Monday -> Tuesday
            "2027-01-01,2027-01-04"})  // New Year's Day (Friday) -> Monday
    void movesForwardToTheNextBusinessDay(LocalDate from, LocalDate expected) {
        assertThat(calendar.nextBusinessDayOnOrAfter(from)).isEqualTo(expected);
    }

    @Test
    void easterMovesSoItsHolidaysMoveToo() {
        assertThat(calendar.isBusinessDay(LocalDate.of(2027, 3, 26))).isFalse(); // Good Friday 2027
        assertThat(calendar.isBusinessDay(LocalDate.of(2027, 4, 2))).isTrue();   // a normal Friday in 2027
    }
}
