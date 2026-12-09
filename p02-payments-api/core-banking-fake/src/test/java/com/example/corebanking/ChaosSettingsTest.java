package com.example.corebanking;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

class ChaosSettingsTest {

    @ParameterizedTest
    @CsvSource({"0,0,0.0", "120000,120000,1.0", "20,10,0.25"})
    void acceptsValuesInsideTheLimits(int delay, int jitter, double failureRate) {
        assertThatNoException().isThrownBy(() -> new ChaosSettings(delay, jitter, failureRate));
    }

    @ParameterizedTest
    @CsvSource({"-1,0,0.0", "120001,0,0.0", "0,-1,0.0", "0,120001,0.0", "0,0,-0.01", "0,0,1.01", "0,0,NaN"})
    void refusesValuesOutsideTheLimits(int delay, int jitter, double failureRate) {
        assertThatIllegalArgumentException().isThrownBy(() -> new ChaosSettings(delay, jitter, failureRate));
    }
}
