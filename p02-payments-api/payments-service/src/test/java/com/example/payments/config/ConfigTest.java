package com.example.payments.config;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ConfigTest {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    @Test
    void aMisspelledCurrencyStopsTheServiceAtStartup() {
        assertThatIllegalArgumentException().isThrownBy(() -> properties(List.of("EUR", "EURO"), null));
    }

    @Test
    void aCurrencyWithoutMinorUnitsIsRefused() {
        // XAU (gold) is an ISO 4217 code, but has no minor units: Money could not represent it.
        assertThatIllegalArgumentException().isThrownBy(() -> properties(List.of("XAU"), null))
                .withMessageContaining("XAU");
    }

    @Test
    void aNegativeHorizonIsRefused() {
        assertThatIllegalArgumentException().isThrownBy(
                () -> new PaymentsProperties.Execution(PARIS, LocalTime.of(16, 0), -1, null));
    }

    @Test
    void withoutABusinessClockStartTheClockIsTheRealOne() {
        Clock clock = new ClockConfig().clock(properties(List.of("EUR"), null));
        assertThat(Duration.between(Instant.now(), clock.instant()).abs()).isLessThan(Duration.ofSeconds(5));
        assertThat(clock.getZone()).isEqualTo(PARIS);
    }

    @Test
    void aBusinessClockStartsAtTheGivenMomentAndKeepsRunning() throws InterruptedException {
        OffsetDateTime start = OffsetDateTime.parse("2026-12-07T09:00:00+01:00");
        Clock clock = new ClockConfig().clock(properties(List.of("EUR"), start));
        Instant first = clock.instant();
        assertThat(Duration.between(start.toInstant(), first).abs()).isLessThan(Duration.ofSeconds(5));
        Thread.sleep(20);
        assertThat(clock.instant()).isAfter(first);
    }

    private static PaymentsProperties properties(List<String> currencies, OffsetDateTime clockStart) {
        return new PaymentsProperties(currencies,
                new PaymentsProperties.Execution(PARIS, LocalTime.of(16, 0), 90, clockStart));
    }
}
