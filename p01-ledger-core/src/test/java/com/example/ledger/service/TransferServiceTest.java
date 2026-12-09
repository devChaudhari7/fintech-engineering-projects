package com.example.ledger.service;

import com.example.ledger.exception.AccountNotFoundException;
import com.example.ledger.exception.CurrencyMismatchException;
import com.example.ledger.exception.ErrorCode;
import com.example.ledger.exception.InsufficientFundsException;
import com.example.ledger.exception.InvalidTransferException;
import com.example.ledger.fee.FeeCalculator;
import com.example.ledger.fee.FlatFee;
import com.example.ledger.fee.PercentageFee;
import com.example.ledger.fee.TieredFee;
import com.example.ledger.model.AccountId;
import com.example.ledger.model.LedgerEntry;
import com.example.ledger.model.Money;
import com.example.ledger.store.InMemoryAccountRepository;
import com.example.ledger.store.InMemoryLedgerRepository;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.util.List;

import static com.example.ledger.service.TestLedger.ALICE;
import static com.example.ledger.service.TestLedger.BOB;
import static com.example.ledger.service.TestLedger.FEES;
import static com.example.ledger.service.TestLedger.NOW;
import static com.example.ledger.service.TestLedger.eur;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class TransferServiceTest {

    @Nested
    class WithoutFees {

        private final TestLedger t = new TestLedger(FeeCalculator.NONE)
                .with(ALICE, eur("100.00"))
                .with(BOB, eur("50.00"));

        @Test
        void movesTheMoneyAndWritesOneDebitAndOneCredit() {
            TransferResult result = t.service.transfer(ALICE, BOB, eur("30.00"), "k-1");

            assertThat(t.balance(ALICE)).isEqualTo(eur("70.00"));
            assertThat(t.balance(BOB)).isEqualTo(eur("80.00"));
            assertThat(result.fee()).isEqualTo(eur("0.00"));
            assertThat(result.postedAt()).isEqualTo(NOW);
            assertThat(result.entries())
                    .extracting(LedgerEntry::accountId, LedgerEntry::amount, LedgerEntry::reference)
                    .containsExactly(
                            tuple(ALICE, eur("-30.00"), result.transferId()),
                            tuple(BOB, eur("30.00"), result.transferId()));
            assertThat(t.ledger.findAll()).containsExactlyElementsOf(result.entries());
            assertThat(t.ledger.findByAccount(ALICE)).extracting(LedgerEntry::amount).containsExactly(eur("-30.00"));
        }

        @Test
        void theWholeBalanceCanBeSent() {
            t.service.transfer(ALICE, BOB, eur("100.00"), "k-1");

            assertThat(t.balance(ALICE)).isEqualTo(eur("0.00"));
        }

        @Test
        void insufficientFundsIsRefusedAndChangesNothing() {
            assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("100.01"), "k-1"))
                    .isInstanceOfSatisfying(InsufficientFundsException.class, e -> {
                        assertThat(e.accountId()).isEqualTo(ALICE);
                        assertThat(e.required()).isEqualTo(eur("100.01"));
                    });
            assertNothingMoved();
        }

        @ParameterizedTest(name = "amount {0}")
        @ValueSource(strings = {"0.00", "-0.01", "-100.00"})
        void zeroAndNegativeAmountsAreRefused(String amount) {
            assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur(amount), "k-1"))
                    .isInstanceOfSatisfying(InvalidTransferException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_TRANSFER))
                    .hasMessageContaining("amount must be positive");
            assertNothingMoved();
        }

        @Test
        void sendingToTheSameAccountIsRefused() {
            assertThatThrownBy(() -> t.service.transfer(ALICE, ALICE, eur("1.00"), "k-1"))
                    .isInstanceOf(InvalidTransferException.class)
                    .hasMessageContaining("to itself");
            assertNothingMoved();
        }

        @Test
        void unknownAccountsAreRefused() {
            AccountId nobody = AccountId.of("100000000099");

            assertThatThrownBy(() -> t.service.transfer(nobody, BOB, eur("1.00"), "k-1"))
                    .isInstanceOfSatisfying(AccountNotFoundException.class,
                            e -> assertThat(e.accountId()).isEqualTo(nobody))
                    .hasMessage("ACCOUNT_NOT_FOUND: account ****0099 does not exist");
            assertThatThrownBy(() -> t.service.transfer(ALICE, nobody, eur("1.00"), "k-2"))
                    .isInstanceOf(AccountNotFoundException.class);
            assertNothingMoved();
        }

        @ParameterizedTest(name = "key \"{0}\"")
        @NullAndEmptySource
        @ValueSource(strings = {" ", "has space", "line\nbreak", "semi;colon",
                "12345678901234567890123456789012345678901234567890123456789012345"}) // 65 characters
        void unusableIdempotencyKeysAreRefused(String key) {
            assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("1.00"), key))
                    .isInstanceOf(InvalidTransferException.class)
                    .hasMessageContaining("idempotency key");
            assertNothingMoved();
        }

        @Test
        void missingArgumentsAreInvalidTransfersNotNullPointerExceptions() {
            assertThatThrownBy(() -> t.service.transfer(null, BOB, eur("1.00"), "k-1"))
                    .isInstanceOf(InvalidTransferException.class);
            assertThatThrownBy(() -> t.service.transfer(ALICE, null, eur("1.00"), "k-1"))
                    .isInstanceOf(InvalidTransferException.class);
            assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, null, "k-1"))
                    .isInstanceOf(InvalidTransferException.class);
        }

        @Test
        void veryLargeAmountsMoveExactly() {
            TestLedger rich = new TestLedger(FeeCalculator.NONE)
                    .with(ALICE, eur("9999999999999999.99"))
                    .with(BOB, eur("0.00"));

            rich.service.transfer(ALICE, BOB, eur("9999999999999999.98"), "big-1");

            assertThat(rich.balance(ALICE)).isEqualTo(eur("0.01"));
            assertThat(rich.balance(BOB)).isEqualTo(eur("9999999999999999.98"));
        }

        @Test
        void aVeryLargeAmountBeyondTheBalanceIsRefused() {
            assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("9999999999999999.99"), "big-1"))
                    .isInstanceOf(InsufficientFundsException.class);
            assertNothingMoved();
        }

        @Test
        void aCreditThatWouldPassEighteenDigitsChangesNothingAtAll() {
            TestLedger full = new TestLedger(FeeCalculator.NONE)
                    .with(ALICE, eur("1.00"))
                    .with(BOB, eur("9999999999999999.99"));

            assertThatIllegalArgumentException()
                    .isThrownBy(() -> full.service.transfer(ALICE, BOB, eur("1.00"), "k-1"));

            // Alice's debit was already computed when Bob's credit failed, but it was never saved.
            assertThat(full.balance(ALICE)).isEqualTo(eur("1.00"));
            assertThat(full.ledger.findAll()).isEmpty();
        }

        private void assertNothingMoved() {
            assertThat(t.balance(ALICE)).isEqualTo(eur("100.00"));
            assertThat(t.balance(BOB)).isEqualTo(eur("50.00"));
            assertThat(t.ledger.findAll()).isEmpty();
        }
    }

    @Nested
    class Currencies {

        @Test
        void anAmountInAnotherCurrencyThanTheAccountsIsRefused() {
            TestLedger t = new TestLedger(FeeCalculator.NONE).with(ALICE, eur("100.00")).with(BOB, eur("0.00"));

            assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, Money.of("10.00", "USD"), "k-1"))
                    .isInstanceOf(CurrencyMismatchException.class)
                    .hasMessage("CURRENCY_MISMATCH: account ****0001 holds EUR, transfer is USD 10.00");
            assertThat(t.balance(ALICE)).isEqualTo(eur("100.00"));
        }

        @Test
        void accountsInDifferentCurrenciesCannotPayEachOther() {
            TestLedger t = new TestLedger(FeeCalculator.NONE)
                    .with(ALICE, eur("100.00"))
                    .with(BOB, Money.of("0.00", "USD"));

            assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("10.00"), "k-1"))
                    .isInstanceOf(CurrencyMismatchException.class)
                    .hasMessageContaining("account ****0002 holds USD");
            assertThat(t.balance(ALICE)).isEqualTo(eur("100.00"));
            assertThat(t.ledger.findAll()).isEmpty();
        }

        @Test
        void aCurrencyMismatchIsReportedBeforeInsufficientFunds() {
            TestLedger t = new TestLedger(FeeCalculator.NONE)
                    .with(ALICE, eur("1.00"))
                    .with(BOB, Money.of("0.00", "USD"));

            assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("50.00"), "k-1"))
                    .isInstanceOf(CurrencyMismatchException.class);
        }
    }

    @Nested
    class WithFees {

        private final TestLedger t = new TestLedger(new FlatFee(eur("0.50")))
                .with(ALICE, eur("100.00"))
                .with(BOB, eur("0.00"));

        @Test
        void theFeeIsPostedAsItsOwnPairOfEntriesToTheFeeAccount() {
            TransferResult result = t.service.transfer(ALICE, BOB, eur("10.00"), "k-1");
            String id = result.transferId();

            assertThat(t.balance(ALICE)).isEqualTo(eur("89.50"));
            assertThat(t.balance(BOB)).isEqualTo(eur("10.00"));
            assertThat(t.balance(FEES)).isEqualTo(eur("0.50"));
            assertThat(result.fee()).isEqualTo(eur("0.50"));
            assertThat(result.entries())
                    .extracting(LedgerEntry::accountId, LedgerEntry::amount, LedgerEntry::reference)
                    .containsExactly(
                            tuple(ALICE, eur("-10.00"), id),
                            tuple(BOB, eur("10.00"), id),
                            tuple(ALICE, eur("-0.50"), id + "/FEE"),
                            tuple(FEES, eur("0.50"), id + "/FEE"));
            // Double entry: the entries of one transfer always add up to zero.
            assertThat(result.entries().stream().map(LedgerEntry::amount).reduce(eur("0.00"), Money::plus))
                    .isEqualTo(eur("0.00"));
        }

        @Test
        void theBalanceMustCoverTheAmountPlusTheFee() {
            TestLedger tight = new TestLedger(new FlatFee(eur("0.50"))).with(ALICE, eur("10.00")).with(BOB, eur("0.00"));

            // Boundary: holding exactly the amount is not enough, because the fee comes on top.
            assertThatThrownBy(() -> tight.service.transfer(ALICE, BOB, eur("10.00"), "k-1"))
                    .isInstanceOfSatisfying(InsufficientFundsException.class,
                            e -> assertThat(e.required()).isEqualTo(eur("10.50")));
            // Amount + fee exactly equal to the balance is fine, and leaves zero.
            tight.service.transfer(ALICE, BOB, eur("9.50"), "k-2");

            assertThat(tight.balance(ALICE)).isEqualTo(eur("0.00"));
            assertThat(tight.balance(FEES)).isEqualTo(eur("0.50"));
        }

        @Test
        void aFeeThatRoundsToZeroWritesNoFeeEntries() {
            TestLedger percent = new TestLedger(PercentageFee.of("0.001")).with(ALICE, eur("100.00")).with(BOB, eur("0.00"));

            TransferResult result = percent.service.transfer(ALICE, BOB, eur("0.01"), "tiny-1");

            assertThat(result.fee()).isEqualTo(eur("0.00"));
            assertThat(result.entries()).hasSize(2);
            assertThat(percent.balance(FEES)).isEqualTo(eur("0.00"));
        }

        @ParameterizedTest(name = "amount {0} -> fee {1}")
        @CsvSource({"100.00, 0.10", "100.01, 0.20", "1000.00, 2.00", "1000.01, 2.50"})
        void tieredFeesChooseTheBandByAmount(String amount, String expectedFee) {
            TieredFee tiered = new TieredFee(List.of(
                    new TieredFee.Tier(eur("100.00"), new FlatFee(eur("0.10"))),
                    new TieredFee.Tier(eur("1000.00"), PercentageFee.of("0.002"))),
                    new FlatFee(eur("2.50")));
            TestLedger tieredLedger = new TestLedger(tiered).with(ALICE, eur("5000.00")).with(BOB, eur("0.00"));

            TransferResult result = tieredLedger.service.transfer(ALICE, BOB, eur(amount), "k-1");

            assertThat(result.fee()).isEqualTo(eur(expectedFee));
            assertThat(tieredLedger.balance(FEES)).isEqualTo(eur(expectedFee));
        }

        @Test
        void theFeeAccountCanItselfSendMoney() {
            // For example a refund paid out of collected fees. The fee account is charged the fee and also
            // receives it, which nets to zero, so it only has to cover the amount.
            t.service.transfer(ALICE, BOB, eur("10.00"), "k-1"); // the fee account now holds 0.50
            t.service.transfer(FEES, BOB, eur("0.25"), "refund-1");

            assertThat(t.balance(FEES)).isEqualTo(eur("0.25"));
            assertThat(t.balance(BOB)).isEqualTo(eur("10.25"));
        }

        @Test
        void aFeeCalculatorThatBreaksItsContractFailsTheTransferAndChangesNothing() {
            TestLedger broken = new TestLedger(amount -> Money.of("1.00", "USD"))
                    .with(ALICE, eur("100.00"))
                    .with(BOB, eur("0.00"));

            assertThatIllegalStateException()
                    .isThrownBy(() -> broken.service.transfer(ALICE, BOB, eur("10.00"), "k-1"))
                    .withMessageContaining("fee calculator returned USD 1.00");
            assertThat(broken.balance(ALICE)).isEqualTo(eur("100.00"));
            assertThat(broken.ledger.findAll()).isEmpty();
        }

        @Test
        void aNegativeFeeIsTreatedAsABugNotAsAPaymentToTheCustomer() {
            TestLedger broken = new TestLedger(amount -> Money.of("-1.00", "EUR"))
                    .with(ALICE, eur("100.00"))
                    .with(BOB, eur("0.00"));

            assertThatIllegalStateException()
                    .isThrownBy(() -> broken.service.transfer(ALICE, BOB, eur("10.00"), "k-1"))
                    .withMessageContaining("fee calculator returned EUR -1.00");
            assertThat(broken.balance(ALICE)).isEqualTo(eur("100.00"));
            assertThat(broken.ledger.findAll()).isEmpty();
        }
    }

    @Test
    void theFeeAccountMustExistWhenTheServiceStarts() {
        InMemoryAccountRepository noFeeAccount = new InMemoryAccountRepository();

        assertThatIllegalStateException()
                .isThrownBy(() -> new TransferService(noFeeAccount, new InMemoryLedgerRepository(),
                        new AccountLocks(), FeeCalculator.NONE, FEES, Clock.systemUTC()))
                .withMessage("fee account ****0000 does not exist");
    }

    @Test
    void transferIdsAreUniqueAndIncreasing() {
        TestLedger t = new TestLedger(FeeCalculator.NONE).with(ALICE, eur("100.00")).with(BOB, eur("0.00"));

        String first = t.service.transfer(ALICE, BOB, eur("1.00"), "k-1").transferId();
        String second = t.service.transfer(ALICE, BOB, eur("1.00"), "k-2").transferId();

        assertThat(first).isEqualTo("T00000001");
        assertThat(second).isEqualTo("T00000002");
    }
}
