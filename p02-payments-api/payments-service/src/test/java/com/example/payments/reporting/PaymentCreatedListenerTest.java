package com.example.payments.reporting;

import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.events.PaymentCreated;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * The daily-totals consumer on H2, called directly with Kafka records: duplicates are ignored, sums are
 * right, unreadable messages are refused. The same consumer behind a real Kafka is tested in EventsIT.
 */
@SpringBootTest
@ActiveProfiles("h2")
class PaymentCreatedListenerTest {

    static final LocalDate DAY = LocalDate.of(2030, 1, 2);

    @Autowired
    PaymentCreatedListener listener;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry meters;
    @Autowired
    ObjectMapper json;

    @MockitoSpyBean
    DailyTotals totals;

    @BeforeEach
    void noTotalsYet() {
        jdbc.update("DELETE FROM processed_event");
        jdbc.update("DELETE FROM payment_daily_totals");
    }

    @Test
    void anEventIsCountedOnceHoweverOftenKafkaDeliversIt() throws Exception {
        String event = event(UUID.randomUUID(), "125.50", "EUR", DAY);
        double counted = consumed("counted");
        double duplicates = consumed("duplicate");

        listener.onPaymentCreated(record(event));
        listener.onPaymentCreated(record(event));
        listener.onPaymentCreated(record(event));

        assertThat(totalsOf(DAY, "EUR")).containsEntry("payment_count", 1L);
        assertThat((BigDecimal) totalsOf(DAY, "EUR").get("total_amount")).isEqualByComparingTo("125.50");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_event", Long.class)).isEqualTo(1);
        assertThat(consumed("counted") - counted).isEqualTo(1);
        assertThat(consumed("duplicate") - duplicates).isEqualTo(2);
    }

    @Test
    void paymentsOfTheSameDayAndCurrencyAddUpAndOthersGetTheirOwnRow() throws Exception {
        listener.onPaymentCreated(record(event(UUID.randomUUID(), "125.50", "EUR", DAY)));
        listener.onPaymentCreated(record(event(UUID.randomUUID(), "74.50", "EUR", DAY)));
        listener.onPaymentCreated(record(event(UUID.randomUUID(), "10", "USD", DAY)));
        listener.onPaymentCreated(record(event(UUID.randomUUID(), "3000", "JPY", DAY.plusDays(1))));

        assertThat(totalsOf(DAY, "EUR")).containsEntry("payment_count", 2L);
        assertThat((BigDecimal) totalsOf(DAY, "EUR").get("total_amount")).isEqualByComparingTo("200.00");
        assertThat((BigDecimal) totalsOf(DAY, "USD").get("total_amount")).isEqualByComparingTo("10");
        assertThat((BigDecimal) totalsOf(DAY.plusDays(1), "JPY").get("total_amount")).isEqualByComparingTo("3000");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_daily_totals", Long.class)).isEqualTo(3);
    }

    @Test
    void anEventWithFieldsAddedLaterIsStillRead() throws Exception {
        ObjectNode newer = (ObjectNode) json.readTree(event(UUID.randomUUID(), "5.00", "EUR", DAY));
        newer.put("channel", "mobile"); // a field version 1 consumers do not know

        listener.onPaymentCreated(record(newer.toString()));

        assertThat(totalsOf(DAY, "EUR")).containsEntry("payment_count", 1L);
    }

    @Test
    void aMessageThatIsNotAPaymentCreatedEventIsRefused() throws Exception {
        assertThatThrownBy(() -> listener.onPaymentCreated(record("this is not JSON")))
                .isInstanceOf(JsonProcessingException.class);
        ObjectNode noAmount = (ObjectNode) json.readTree(event(UUID.randomUUID(), "5.00", "EUR", DAY));
        noAmount.remove("amount");
        assertThatThrownBy(() -> listener.onPaymentCreated(record(noAmount.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a complete PaymentCreated event");
        ObjectNode otherType = (ObjectNode) json.readTree(event(UUID.randomUUID(), "5.00", "EUR", DAY));
        otherType.put("eventType", "PaymentCancelled");
        assertThatThrownBy(() -> listener.onPaymentCreated(record(otherType.toString())))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_event", Long.class)).isZero();
    }

    @Test
    void theConsumerLogsUnderTheCorrelationIdOfTheRequestThatCreatedThePayment() throws Exception {
        List<String> seen = new ArrayList<>();
        doAnswer(call -> {
            seen.add(MDC.get(CorrelationIdFilter.MDC_KEY));
            return call.callRealMethod();
        }).when(totals).count(any(), any());

        listener.onPaymentCreated(record(event(UUID.randomUUID(), "5.00", "EUR", DAY)));

        assertThat(seen).containsExactly("corr-listener-1");
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull(); // not left on the consumer thread
    }

    private String event(UUID eventId, String amount, String currency, LocalDate executionDate) throws Exception {
        return json.writeValueAsString(new PaymentCreated(eventId, PaymentCreated.TYPE, PaymentCreated.SCHEMA_VERSION,
                Instant.parse("2026-12-09T09:00:00Z"), UUID.randomUUID(), "payments-client", amount, currency,
                executionDate, "FR76****0115", "DE59****1001", "corr-listener-1"));
    }

    private static ConsumerRecord<String, String> record(String value) {
        return new ConsumerRecord<>("payments.payment-created", 0, 0L, "key", value);
    }

    private Map<String, Object> totalsOf(LocalDate day, String currency) {
        return jdbc.queryForMap("SELECT payment_count, total_amount FROM payment_daily_totals"
                + " WHERE execution_date = ? AND currency = ?", day, currency);
    }

    private double consumed(String result) {
        return meters.counter("payments.events.consumed", "result", result).count();
    }
}
