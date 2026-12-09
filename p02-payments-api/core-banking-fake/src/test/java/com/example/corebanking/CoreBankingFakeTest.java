package com.example.corebanking;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The whole fake, started once (MockMvc, no real port). After every test the chaos settings go back to
 * the ones from application.yml, so no test depends on the order JUnit happens to run them in.
 */
@SpringBootTest(properties = "fake.unknown-accounts=FR7699999000010000000004092")
@AutoConfigureMockMvc
class CoreBankingFakeTest {

    private static final String OPEN = "FR7699999000010000000000115";
    private static final String BLOCKED = "FR7699999000010000000003801";
    private static final String CLOSED = "FR7699999000010000000003995";
    private static final String UNKNOWN = "FR7699999000010000000004092";

    @Autowired MockMvc mvc;
    @Autowired Chaos chaos;
    @Autowired FakeProperties properties;
    @Autowired MeterRegistry meters;

    @AfterEach
    void backToTheStartingSettings() {
        chaos.replace(properties.chaos());
    }

    @Test
    void startsWithTheSettingsFromApplicationYml() throws Exception {
        mvc.perform(get("/admin/chaos"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delayMs").value(20))
                .andExpect(jsonPath("$.jitterMs").value(10))
                .andExpect(jsonPath("$.failureRate").value(0.0));
    }

    @ParameterizedTest
    @CsvSource({OPEN + ",OPEN", BLOCKED + ",BLOCKED", CLOSED + ",CLOSED"})
    void reportsTheAccountStatus(String account, String expected) throws Exception {
        mvc.perform(get("/core/accounts/{a}/status", account))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountNumber").value(account))
                .andExpect(jsonPath("$.status").value(expected));
    }

    @Test
    void anAccountCoreBankingDoesNotKnowIs404() throws Exception {
        mvc.perform(get("/core/accounts/{a}/status", UNKNOWN)).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(strings = {"fr7699999000010000000000115", "FR76", "FR76-9999"})
    void aMalformedAccountNumberIs400(String account) throws Exception {
        mvc.perform(get("/core/accounts/{a}/status", account)).andExpect(status().isBadRequest());
    }

    @Test
    void aFailureRateOfOneFailsEveryCallWith503() throws Exception {
        setChaos("{\"delayMs\":0,\"jitterMs\":0,\"failureRate\":1.0}");
        for (int i = 0; i < 3; i++) {
            mvc.perform(get("/core/accounts/{a}/status", OPEN)).andExpect(status().isServiceUnavailable());
        }
    }

    @Test
    void theDelayIsAppliedBeforeAnswering() throws Exception {
        setChaos("{\"delayMs\":200,\"jitterMs\":0,\"failureRate\":0.0}");
        long start = System.nanoTime();
        mvc.perform(get("/core/accounts/{a}/status", OPEN)).andExpect(status().isOk());
        assertThat((System.nanoTime() - start) / 1_000_000).isGreaterThanOrEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"delayMs\":-1,\"jitterMs\":0,\"failureRate\":0.0}",
            "{\"delayMs\":0,\"jitterMs\":0,\"failureRate\":1.5}",
            "{\"delayMs\":0,\"jitterMs\":999999,\"failureRate\":0.0}"})
    void invalidSettingsAreRefusedWithTheReason(String body) throws Exception {
        mvc.perform(put("/admin/chaos").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("must be between")));
        assertThat(chaos.current()).isEqualTo(properties.chaos());
    }

    @Test
    void aBodyThatIsNotJsonIsRefusedToo() throws Exception {
        mvc.perform(put("/admin/chaos").contentType(MediaType.APPLICATION_JSON).content("slow please"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("must be JSON")));
    }

    @Test
    void countsCallsByOutcomeAndTracksCallsInFlight() throws Exception {
        double answeredBefore = counter("answered");
        double failedBefore = counter("failed");
        mvc.perform(get("/core/accounts/{a}/status", OPEN)).andExpect(status().isOk());
        setChaos("{\"delayMs\":0,\"jitterMs\":0,\"failureRate\":1.0}");
        mvc.perform(get("/core/accounts/{a}/status", OPEN)).andExpect(status().isServiceUnavailable());

        assertThat(counter("answered")).isEqualTo(answeredBefore + 1);
        assertThat(counter("failed")).isEqualTo(failedBefore + 1);
        assertThat(meters.get("corebanking.requests.inflight").gauge().value()).isZero();
    }

    @Test
    void masksAllButCountryCheckDigitsAndLastFour() {
        assertThat(AccountStatusController.masked(OPEN)).isEqualTo("FR76****0115");
    }

    private void setChaos(String json) throws Exception {
        mvc.perform(put("/admin/chaos").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isOk());
    }

    private double counter(String outcome) {
        return meters.get("corebanking.requests").tag("outcome", outcome).counter().count();
    }
}
