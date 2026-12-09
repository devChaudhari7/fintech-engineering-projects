package com.example.payments.validation;

import com.example.payments.config.PaymentsProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 16:00 Paris cut-off. Instants are written in UTC: Paris is UTC+1 in winter and UTC+2 in summer. */
class CutOffPolicyTest {

    private final CutOffPolicy policy = new CutOffPolicy(new PaymentsProperties(List.of("EUR"),
            new PaymentsProperties.Execution(ZoneId.of("Europe/Paris"), LocalTime.of(16, 0), 90, null)));

    @ParameterizedTest(name = "{2}")
    @CsvSource(delimiter = '|', value = {
            "2026-12-09T14:59:59.999Z | 2026-12-09 | Wednesday 15:59:59.999 Paris: still today",
            "2026-12-09T15:00:00Z     | 2026-12-10 | Wednesday 16:00:00.000 Paris: the cut-off itself counts as late",
            "2026-12-11T15:30:00Z     | 2026-12-14 | Friday 16:30: Monday",
            "2026-12-24T15:30:00Z     | 2026-12-28 | 24 December 16:30: Christmas and the weekend are skipped",
            "2026-07-15T13:59:59Z     | 2026-07-15 | summer, 15:59:59 Paris: today",
            "2026-07-15T14:00:00Z     | 2026-07-16 | summer, 16:00 Paris is 14:00 UTC: tomorrow"})
    void paymentsForTodayMoveAfterTheCutOff(Instant now, LocalDate expected, String scenario) {
        assertThat(policy.executionDate(policy.today(now), now)).isEqualTo(expected);
    }

    @Test
    void aFutureDateIsKeptWhateverTheTime() {
        Instant wednesdayEvening = Instant.parse("2026-12-09T17:00:00Z");
        assertThat(policy.executionDate(LocalDate.of(2026, 12, 10), wednesdayEvening)).isEqualTo(LocalDate.of(2026, 12, 10));
    }

    @Test
    void aFutureDateOnAWeekendMovesToMonday() {
        Instant now = Instant.parse("2026-12-09T09:00:00Z");
        assertThat(policy.executionDate(LocalDate.of(2026, 12, 12), now)).isEqualTo(LocalDate.of(2026, 12, 14));
    }

    @Test
    void aRequestThatCrossedMidnightCountsAsToday() {
        Instant justAfterMidnight = Instant.parse("2026-12-09T23:00:01Z"); // 10 December 00:00:01 in Paris
        assertThat(policy.executionDate(LocalDate.of(2026, 12, 9), justAfterMidnight)).isEqualTo(LocalDate.of(2026, 12, 10));
    }

    @Test
    void todayIsJudgedInParisNotInUtc() {
        assertThat(policy.today(Instant.parse("2026-12-09T23:30:00Z"))).isEqualTo(LocalDate.of(2026, 12, 10));
    }
}
