package com.example.ledger.service;

import com.example.ledger.exception.IdempotencyKeyConflictException;
import com.example.ledger.exception.InsufficientFundsException;
import com.example.ledger.fee.FlatFee;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.example.ledger.service.TestLedger.ALICE;
import static com.example.ledger.service.TestLedger.BOB;
import static com.example.ledger.service.TestLedger.FEES;
import static com.example.ledger.service.TestLedger.eur;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdempotencyTest {

    private final TestLedger t = new TestLedger(new FlatFee(eur("0.50")))
            .with(ALICE, eur("1000.00"))
            .with(BOB, eur("0.00"));

    @Test
    void aRepeatedCallWithTheSameKeyReturnsTheFirstResultAndMovesMoneyOnce() {
        TransferResult first = t.service.transfer(ALICE, BOB, eur("100.00"), "pay-42");
        TransferResult second = t.service.transfer(ALICE, BOB, eur("100.00"), "pay-42");

        assertThat(second).isSameAs(first);
        assertThat(t.balance(ALICE)).isEqualTo(eur("899.50")); // 100.00 + 0.50 fee, taken once
        assertThat(t.balance(BOB)).isEqualTo(eur("100.00"));
        assertThat(t.balance(FEES)).isEqualTo(eur("0.50"));
        assertThat(t.ledger.findAll()).hasSize(4);
    }

    @Test
    void differentKeysAreDifferentTransfers() {
        t.service.transfer(ALICE, BOB, eur("100.00"), "pay-1");
        t.service.transfer(ALICE, BOB, eur("100.00"), "pay-2");

        assertThat(t.balance(BOB)).isEqualTo(eur("200.00"));
    }

    @Test
    void reusingAKeyForADifferentTransferIsRefused() {
        t.service.transfer(ALICE, BOB, eur("100.00"), "pay-42");

        assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("999.00"), "pay-42"))
                .isInstanceOf(IdempotencyKeyConflictException.class)
                .hasMessageContaining("'pay-42' was already used for a different transfer");
        assertThat(t.balance(BOB)).isEqualTo(eur("100.00"));
    }

    @Test
    void aRejectedAttemptDoesNotUseUpTheKey() {
        assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("5000.00"), "pay-7"))
                .isInstanceOf(InsufficientFundsException.class);

        t.with(ALICE, eur("10000.00")); // the customer tops up the account
        TransferResult retry = t.service.transfer(ALICE, BOB, eur("5000.00"), "pay-7");

        assertThat(retry.amount()).isEqualTo(eur("5000.00"));
        assertThat(t.balance(BOB)).isEqualTo(eur("5000.00"));
    }

    @Test
    @Timeout(60)
    void duplicatesSentAtTheSameMomentFromEightThreadsMoveMoneyExactlyOnce() throws Exception {
        int rounds = 200;
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < rounds; round++) {
                String key = "dup-" + round;
                // The barrier releases all 8 calls at the same instant, so they really race for the key.
                CyclicBarrier together = new CyclicBarrier(threads);
                List<Future<TransferResult>> calls = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    calls.add(pool.submit(() -> {
                        together.await();
                        return t.service.transfer(ALICE, BOB, eur("1.00"), key);
                    }));
                }
                Set<String> transferIds = new HashSet<>();
                for (Future<TransferResult> call : calls) {
                    transferIds.add(call.get().transferId());
                }
                assertThat(transferIds).as("round %d: every caller got the same transfer", round).hasSize(1);
            }
        } finally {
            pool.shutdownNow();
        }

        // 200 transfers of 1.00 + 0.50 fee each, not 1,600.
        assertThat(t.balance(BOB)).isEqualTo(eur("200.00"));
        assertThat(t.balance(ALICE)).isEqualTo(eur("700.00"));
        assertThat(t.ledger.findAll()).hasSize(rounds * 4);
    }
}
