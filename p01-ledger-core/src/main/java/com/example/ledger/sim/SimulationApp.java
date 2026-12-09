package com.example.ledger.sim;

import com.example.ledger.sim.TransferSimulation.Config;
import com.example.ledger.sim.TransferSimulation.FeeMode;
import com.example.ledger.sim.TransferSimulation.Report;

import java.io.PrintStream;
import java.util.Arrays;
import java.util.Locale;

/**
 * Command-line entry point. {@code mvn -q exec:java} runs the spec's experiment with the defaults
 * (50 accounts, 8 threads, 10,000 transfers, tiered fees) and prints the report.
 */
public final class SimulationApp {

    static final String USAGE = """
            usage: mvn -q exec:java "-Dexec.args=[options]"
              --transfers N   number of random transfers (default 10000)
              --threads N     worker threads (default 8)
              --accounts N    customer accounts, EUR 10000.00 each (default 50)
              --seed N        random seed: the same seed gives the same requests (default 42)
              --fees MODE     none | flat | percentage | tiered (default tiered)
            """;

    private SimulationApp() {
    }

    public static void main(String[] args) throws InterruptedException {
        int exitCode = run(args, System.out);
        if (exitCode != 0) {
            System.exit(exitCode); // a non-zero exit code tells a script or CI job that something failed
        }
    }

    /** Separate from main so tests can call it without System.exit ending the test JVM. */
    static int run(String[] args, PrintStream out) throws InterruptedException {
        if (Arrays.asList(args).contains("--help")) {
            out.print(USAGE);
            return 0;
        }
        Config config;
        try {
            config = parse(args);
        } catch (IllegalArgumentException e) {
            out.println("error: " + e.getMessage());
            out.print(USAGE);
            return 2;
        }
        Report report = new TransferSimulation(config).run();
        print(report, out);
        return report.invariantHeld() ? 0 : 1;
    }

    static Config parse(String[] args) {
        Config defaults = Config.defaults();
        int transfers = defaults.transfers();
        int threads = defaults.threads();
        int accounts = defaults.accounts();
        long seed = defaults.seed();
        FeeMode fees = defaults.fees();
        for (int i = 0; i < args.length; i += 2) {
            String option = args[i];
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("missing value for " + option);
            }
            String value = args[i + 1];
            switch (option) {
                case "--transfers" -> transfers = parseInt(option, value);
                case "--threads" -> threads = parseInt(option, value);
                case "--accounts" -> accounts = parseInt(option, value);
                case "--seed" -> seed = parseLong(option, value);
                case "--fees" -> fees = parseFees(value);
                default -> throw new IllegalArgumentException("unknown option " + option);
            }
        }
        return new Config(accounts, threads, transfers, seed, fees); // Config validates the ranges
    }

    static void print(Report report, PrintStream out) {
        Config config = report.config();
        // Locale.ROOT: the same digits and separators on every machine, whatever its language settings.
        out.printf(Locale.ROOT, "Ledger concurrency simulation%n");
        out.printf(Locale.ROOT, "  accounts         : %,d customer accounts x %s, plus 1 fee account%n",
                config.accounts(), Config.OPENING_BALANCE);
        out.printf(Locale.ROOT, "  workload         : %,d random transfers (seed %d) of EUR 0.01 to %s on %d threads, fees %s%n",
                config.transfers(), config.seed(), Config.MAX_TRANSFER.amount(), config.threads(), config.fees());
        out.printf(Locale.ROOT, "  posted           : %,d%n", report.posted());
        out.printf(Locale.ROOT, "  rejected (funds) : %,d%n", report.rejectedForFunds());
        out.printf(Locale.ROOT, "  rejected (other) : %,d%n", report.rejectedOther());
        out.printf(Locale.ROOT, "  elapsed          : %,.1f ms (%,.0f requests/s, posted or rejected)%n",
                report.elapsed().toNanos() / 1_000_000.0, report.requestsPerSecond());
        out.printf(Locale.ROOT, "  opening total    : %s%n", report.openingTotal());
        out.printf(Locale.ROOT, "  closing total    : %s%n", report.closingTotal());
        out.printf(Locale.ROOT, "  fees collected   : %s%n", report.feesCollected());
        out.printf(Locale.ROOT, "  mid-run audits   : %,d consistent snapshots, %,d differed from the opening total%n",
                report.auditSnapshots(), report.auditMismatches());
        out.printf(Locale.ROOT, "  deadlock         : none found in %,d checks of the JVM; all %d worker threads finished%n",
                report.deadlockChecks(), config.threads());
        out.printf(Locale.ROOT, "  INVARIANT HELD   : %s%n", report.invariantHeld() ? "YES" : "NO");
        out.printf(Locale.ROOT, "  transfer log     : logs/transfers.log (one line per transfer, accounts masked)%n");
    }

    private static int parseInt(String option, String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " needs a whole number, got '" + value + "'", e);
        }
    }

    private static long parseLong(String option, String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " needs a whole number, got '" + value + "'", e);
        }
    }

    private static FeeMode parseFees(String value) {
        try {
            return FeeMode.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("--fees must be none, flat, percentage or tiered, got '" + value + "'", e);
        }
    }
}
