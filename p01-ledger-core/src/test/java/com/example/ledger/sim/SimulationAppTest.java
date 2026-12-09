package com.example.ledger.sim;

import com.example.ledger.sim.TransferSimulation.Config;
import com.example.ledger.sim.TransferSimulation.FeeMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class SimulationAppTest {

    @Test
    void aSmallRunPrintsTheReportAndExitsWithZero() throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        int exitCode = SimulationApp.run(
                new String[] {"--transfers", "400", "--threads", "4", "--accounts", "10", "--seed", "7", "--fees", "percentage"},
                new PrintStream(buffer, true, StandardCharsets.UTF_8));

        String output = buffer.toString(StandardCharsets.UTF_8);
        assertThat(exitCode).isZero();
        assertThat(output).contains(
                "10 customer accounts",
                "400 random transfers (seed 7)",
                "on 4 threads, fees PERCENTAGE",
                "opening total    : EUR 100000.00",
                "closing total    : EUR 100000.00",
                "deadlock         : none found in",
                "all 4 worker threads finished",
                "INVARIANT HELD   : YES");
    }

    @Test
    void helpPrintsTheUsage() throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        int exitCode = SimulationApp.run(new String[] {"--help"}, new PrintStream(buffer, true, StandardCharsets.UTF_8));

        assertThat(exitCode).isZero();
        assertThat(buffer.toString(StandardCharsets.UTF_8)).startsWith("usage:");
    }

    @ParameterizedTest(name = "\"{0}\"")
    @ValueSource(strings = {"--transfers abc", "--seed x", "--fees cheap", "--colour blue", "--threads", "--threads 0",
            "--accounts 1"})
    void badArgumentsPrintAnErrorAndTheUsageAndExitWithTwo(String arguments) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        int exitCode = SimulationApp.run(arguments.split(" "), new PrintStream(buffer, true, StandardCharsets.UTF_8));

        assertThat(exitCode).isEqualTo(2);
        assertThat(buffer.toString(StandardCharsets.UTF_8)).startsWith("error: ").contains("usage:");
    }

    @Test
    void parseAppliesTheDefaultsForMissingOptions() {
        Config config = SimulationApp.parse(new String[] {"--fees", "NONE", "--seed", "99"});

        assertThat(config).isEqualTo(new Config(50, 8, 10_000, 99L, FeeMode.NONE));
    }

    @Test
    void configRejectsNegativeTransfers() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Config(50, 8, -1, 42L, FeeMode.NONE));
    }
}
