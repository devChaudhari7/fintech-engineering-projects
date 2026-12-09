package com.example.ledger.sim;

import com.example.ledger.model.Account;
import com.example.ledger.model.AccountId;
import com.example.ledger.model.LedgerEntry;
import com.example.ledger.model.Money;
import com.example.ledger.sim.TransferSimulation.Config;
import com.example.ledger.sim.TransferSimulation.FeeMode;
import com.example.ledger.sim.TransferSimulation.Report;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The spec's concurrency proof: 10,000 random transfers on 8 threads across 50 accounts must keep the total
 * money in the system unchanged and must never deadlock. Run for every fee mode: NONE takes two locks per
 * transfer; FLAT and TIERED always take a third one, on the fee account; PERCENTAGE mixes both, because
 * 0.2% of a tiny amount rounds to a zero fee, which needs no fee-account lock.
 */
class ConcurrencyTest {

    private static final Currency EUR = Money.currency("EUR");
    private static final Money EXPECTED_TOTAL = Money.of("500000.00", "EUR"); // 50 x 10,000.00

    @ParameterizedTest(name = "fees {0}")
    @EnumSource(FeeMode.class)
    @Timeout(120) // backstop; the simulation itself gives up after 30 s and names any deadlocked threads
    void tenThousandRandomTransfersOnEightThreadsKeepTheTotalAndNeverDeadlock(FeeMode fees) throws Exception {
        Config config = Config.defaults().withFees(fees);
        assertThat(List.of(config.transfers(), config.threads(), config.accounts())).containsExactly(10_000, 8, 50);
        TransferSimulation simulation = new TransferSimulation(config);

        Report report = simulation.run(); // throws if the workers deadlock or time out

        // 1. No deadlock: run() returned, so every worker finished, and the JVM reports no stuck threads.
        assertThat(DeadlockWatchdog.deadlockedThreads(TransferSimulation.THREAD_PREFIX)).isEmpty();

        // 2. Every request was handled: posted, or refused for lack of funds. Nothing else went wrong.
        assertThat(report.posted() + report.rejectedForFunds() + report.rejectedOther()).isEqualTo(10_000);
        assertThat(report.rejectedOther()).isZero();
        assertThat(report.posted()).isPositive();

        // 3. The total never changed: at the start, at the end, and in every consistent snapshot the
        //    auditor took WHILE the transfers were running.
        assertThat(report.openingTotal()).isEqualTo(EXPECTED_TOTAL);
        assertThat(report.closingTotal()).isEqualTo(EXPECTED_TOTAL);
        assertThat(report.auditSnapshots()).isPositive();
        assertThat(report.auditMismatches()).isZero();
        assertThat(report.invariantHeld()).isTrue();

        // 4. Check again from the raw data, without trusting the report.
        List<Account> accounts = simulation.accounts().findAll();
        List<LedgerEntry> entries = simulation.ledger().findAll();
        assertThat(accounts.stream().map(Account::balance).reduce(Money.zero(EUR), Money::plus)).isEqualTo(EXPECTED_TOTAL);
        assertThat(accounts).allSatisfy(account -> assertThat(account.balance().isNegative()).isFalse());

        // 5. Reconciliation: every account's opening balance plus its ledger entries equals its balance now.
        Map<AccountId, Money> movement = entries.stream()
                .collect(Collectors.toMap(LedgerEntry::accountId, LedgerEntry::amount, Money::plus));
        for (Account account : accounts) {
            Money opening = account.id().equals(simulation.feeAccountId()) ? Money.zero(EUR) : Config.OPENING_BALANCE;
            assertThat(opening.plus(movement.getOrDefault(account.id(), Money.zero(EUR))))
                    .as("reconciliation of account %s", account.id())
                    .isEqualTo(account.balance());
        }

        // 6. Double entry: every posting (a transfer, or its fee) nets to zero, and the entry count matches.
        Map<String, Money> netByReference = entries.stream()
                .collect(Collectors.toMap(LedgerEntry::reference, LedgerEntry::amount, Money::plus));
        assertThat(netByReference.values()).allSatisfy(net -> assertThat(net.isZero()).isTrue());
        int feePostings = (int) netByReference.keySet().stream().filter(reference -> reference.endsWith("/FEE")).count();
        switch (fees) {
            case NONE -> assertThat(feePostings).isZero();
            case FLAT, TIERED -> assertThat(feePostings).isEqualTo(report.posted()); // these fees are never zero
            case PERCENTAGE -> assertThat(feePostings).isBetween(1, report.posted()); // EUR 2.50 or less: zero fee
        }
        assertThat(entries).hasSize(2 * report.posted() + 2 * feePostings);
        assertThat(report.feesCollected())
                .isEqualTo(simulation.accounts().findById(simulation.feeAccountId()).orElseThrow().balance());
    }
}
