package com.example.ledger.service;

import com.example.ledger.fee.FeeCalculator;
import com.example.ledger.model.AccountId;
import com.example.ledger.model.Money;
import org.junit.jupiter.api.Test;

import static com.example.ledger.service.TestLedger.ALICE;
import static com.example.ledger.service.TestLedger.BOB;
import static com.example.ledger.service.TestLedger.eur;
import static org.assertj.core.api.Assertions.assertThat;

class LedgerAuditorTest {

    @Test
    void totalsOnlyTheRequestedCurrencyAndIsUnchangedByTransfers() {
        TestLedger t = new TestLedger(FeeCalculator.NONE)
                .with(ALICE, eur("100.00"))
                .with(BOB, eur("50.00"))
                .with(AccountId.of("200000000001"), Money.of("999.00", "USD"));
        LedgerAuditor auditor = new LedgerAuditor(t.accounts, t.locks);

        assertThat(auditor.totalBalance(Money.currency("EUR"))).isEqualTo(eur("150.00")); // incl. the empty fee account
        assertThat(auditor.totalBalance(Money.currency("USD"))).isEqualTo(Money.of("999.00", "USD"));

        t.service.transfer(ALICE, BOB, eur("25.00"), "k-1");

        assertThat(auditor.totalBalance(Money.currency("EUR"))).isEqualTo(eur("150.00"));
    }
}
