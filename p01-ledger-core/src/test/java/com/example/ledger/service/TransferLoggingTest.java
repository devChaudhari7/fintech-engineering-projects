package com.example.ledger.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.example.ledger.exception.InsufficientFundsException;
import com.example.ledger.exception.InvalidTransferException;
import com.example.ledger.fee.FlatFee;
import com.example.ledger.model.Money;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.example.ledger.service.TestLedger.ALICE;
import static com.example.ledger.service.TestLedger.BOB;
import static com.example.ledger.service.TestLedger.eur;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Checks the logging requirements by capturing what TransferService really writes: one line per transfer,
 * a correlation id in the MDC, and never a full account number.
 */
class TransferLoggingTest {

    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(TransferService.class);
    private final List<ILoggingEvent> lines = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> capture = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            // Logback reads the MDC lazily; make it copy the values now, while corrId is still set.
            event.prepareForDeferredProcessing();
            lines.add(event);
        }
    };
    private final TestLedger t = new TestLedger(new FlatFee(eur("0.50")))
            .with(ALICE, eur("100.00"))
            .with(BOB, eur("0.00"));
    private Level originalLevel;
    private boolean originalAdditivity;

    @BeforeEach
    void captureTheServiceLog() {
        originalLevel = serviceLogger.getLevel();
        originalAdditivity = serviceLogger.isAdditive();
        serviceLogger.setLevel(Level.INFO);  // logback-test.xml switches this logger off for the other tests
        serviceLogger.setAdditive(false);    // keep the captured lines out of the console
        capture.start();
        serviceLogger.addAppender(capture);
    }

    @AfterEach
    void restoreTheLogger() {
        serviceLogger.detachAppender(capture);
        capture.stop();
        serviceLogger.setLevel(originalLevel);
        serviceLogger.setAdditive(originalAdditivity);
        MDC.clear();
    }

    @Test
    void aPostedTransferWritesExactlyOneInfoLineWithACorrelationIdAndMaskedAccounts() {
        TransferResult result = t.service.transfer(ALICE, BOB, eur("10.00"), "k-1");

        assertThat(lines).singleElement().satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.INFO);
            assertThat(line.getFormattedMessage())
                    .contains("POSTED", result.transferId(), "from=****0001", "to=****0002",
                            "amount=EUR 10.00", "fee=EUR 0.50")
                    .doesNotContain(ALICE.value())
                    .doesNotContain(BOB.value());
            assertThat(line.getMDCPropertyMap()).containsEntry(TransferService.CORRELATION_ID, result.correlationId());
        });
        assertThat(result.correlationId()).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(MDC.get(TransferService.CORRELATION_ID))
                .as("the MDC is cleaned up, so the next request on this pooled thread starts clean")
                .isNull();
    }

    @Test
    void everyCallGetsItsOwnCorrelationId() {
        String first = t.service.transfer(ALICE, BOB, eur("1.00"), "k-1").correlationId();
        String second = t.service.transfer(ALICE, BOB, eur("1.00"), "k-2").correlationId();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void aCorrelationIdSetByTheCallerIsReusedAndLeftInPlace() {
        MDC.put(TransferService.CORRELATION_ID, "from-web-filter-123");

        TransferResult result = t.service.transfer(ALICE, BOB, eur("1.00"), "k-1");

        assertThat(result.correlationId()).isEqualTo("from-web-filter-123");
        assertThat(lines.get(0).getMDCPropertyMap()).containsEntry("corrId", "from-web-filter-123");
        assertThat(MDC.get(TransferService.CORRELATION_ID)).isEqualTo("from-web-filter-123"); // the caller owns it
    }

    @Test
    void aRejectionWritesOneInfoLineWithTheErrorCodeAndNoAccountNumbers() {
        assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("500.00"), "k-1"))
                .isInstanceOf(InsufficientFundsException.class)
                .hasMessageNotContaining(ALICE.value()); // exception messages are masked too

        assertThat(lines).singleElement().satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.INFO);
            assertThat(line.getFormattedMessage())
                    .contains("REJECTED", "code=INSUFFICIENT_FUNDS", "from=****0001", "needs EUR 500.50")
                    .doesNotContain(ALICE.value())
                    .doesNotContain(BOB.value());
            assertThat(line.getMDCPropertyMap()).containsKey(TransferService.CORRELATION_ID);
        });
    }

    @Test
    void aReplayWritesOneInfoLineThatPointsToTheOriginalCall() {
        TransferResult first = t.service.transfer(ALICE, BOB, eur("1.00"), "k-1");
        lines.clear();

        t.service.transfer(ALICE, BOB, eur("1.00"), "k-1");

        assertThat(lines).singleElement().satisfies(line -> assertThat(line.getFormattedMessage())
                .contains("REPLAYED", first.transferId(), "originalCorrId=" + first.correlationId(), "no money moved"));
    }

    @Test
    void anUnexpectedFailureWritesOneErrorLineWithTheStackTrace() {
        TestLedger broken = new TestLedger(amount -> Money.of("1.00", "USD")) // a buggy fee calculator
                .with(ALICE, eur("100.00"))
                .with(BOB, eur("0.00"));

        assertThatIllegalStateException().isThrownBy(() -> broken.service.transfer(ALICE, BOB, eur("1.00"), "k-1"));

        assertThat(lines).singleElement().satisfies(line -> {
            assertThat(line.getLevel()).isEqualTo(Level.ERROR);
            assertThat(line.getFormattedMessage()).contains("FAILED", "from=****0001").doesNotContain(ALICE.value());
            assertThat(line.getThrowableProxy()).isNotNull();
        });
    }

    @Test
    void anInvalidIdempotencyKeyIsNeverWrittenToTheLog() {
        // A line break in the key would let a caller forge a fake log line.
        assertThatThrownBy(() -> t.service.transfer(ALICE, BOB, eur("1.00"), "abc\n2026-12-09 INFO FAKE LINE"))
                .isInstanceOf(InvalidTransferException.class);

        assertThat(lines).singleElement().satisfies(line -> assertThat(line.getFormattedMessage())
                .contains("key=<invalid>")
                .doesNotContain("FAKE LINE"));
    }
}
