package com.example.payments.events;

import com.example.ledger.model.Money;
import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.corebanking.AccountStatus;
import com.example.payments.corebanking.CoreBankingClient;
import com.example.payments.domain.AccountEntity;
import com.example.payments.domain.AccountKind;
import com.example.payments.domain.AccountRepository;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentRepository;
import com.example.payments.idempotency.IdempotencyStore;
import com.example.payments.processing.PaymentService;
import com.example.payments.support.MutableClock;
import com.example.payments.support.TestData;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static com.example.payments.support.TestData.instruction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * The outbox on H2, with Kafka replaced by a mock: the event is stored with the payment, and the relay
 * marks an event published only once Kafka has acknowledged it. The real Kafka is tested in EventsIT.
 */
@SpringBootTest(properties = "payments.outbox.send-timeout=300ms")
@ActiveProfiles("h2")
class OutboxTest {

    static final Instant MORNING = Instant.parse("2026-12-09T09:00:00Z");
    static final String CLIENT = "payments-client";

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClock {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(MORNING, ZoneId.of("Europe/Paris"));
        }
    }

    @Autowired
    PaymentService service;
    @Autowired
    OutboxRelay relay;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    AccountRepository accounts;
    @Autowired
    PaymentRepository payments;
    @Autowired
    IdempotencyStore idempotency;
    @Autowired
    MeterRegistry meters;
    @Autowired
    ObjectMapper json;

    @MockitoBean
    CoreBankingClient coreBanking;
    @MockitoBean
    KafkaTemplate<String, String> kafka;
    @MockitoSpyBean
    OutboxWriter outbox;

    /** What the mocked Kafka was asked to send, in order. */
    final List<ProducerRecord<String, String>> sent = new ArrayList<>();

    @BeforeEach
    void freshDatabase() {
        clock.set(MORNING);
        when(coreBanking.accountStatus(any())).thenReturn(AccountStatus.OPEN);
        jdbc.update("DELETE FROM outbox_event");
        jdbc.update("DELETE FROM ledger_entry");
        jdbc.update("DELETE FROM idempotency_record");
        jdbc.update("DELETE FROM payment");
        jdbc.update("DELETE FROM account");
        accounts.save(AccountEntity.open(TestData.DEBTOR_IBAN, "Alice Martin", AccountKind.CUSTOMER,
                Money.of("1000.00", "EUR"), MORNING));
        accounts.save(AccountEntity.open("CLEARINGEUR", "Clearing EUR", AccountKind.CLEARING,
                Money.of("0.00", "EUR"), MORNING));
    }

    @AfterEach
    void noCorrelationIdLeftBehind() {
        MDC.remove(CorrelationIdFilter.MDC_KEY);
    }

    @Test
    void aPaymentAndItsEventAreStoredTogether() throws Exception {
        MDC.put(CorrelationIdFilter.MDC_KEY, "corr-outbox-1");
        UUID paymentId = service.submit(CLIENT, "key-outbox-1", instruction("125.50")).paymentId();

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM outbox_event");
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("aggregate_id")).isEqualTo(paymentId);
        assertThat(row.get("event_type")).isEqualTo("PaymentCreated");
        assertThat(row.get("topic")).isEqualTo("payments.payment-created");
        assertThat(row.get("published_at")).isNull();
        String payload = (String) row.get("payload");
        JsonNode event = json.readTree(payload);
        assertThat(event.path("eventId").asText()).isEqualTo(row.get("id").toString());
        assertThat(event.path("eventType").asText()).isEqualTo("PaymentCreated");
        assertThat(event.path("schemaVersion").asInt()).isEqualTo(1);
        assertThat(event.path("paymentId").asText()).isEqualTo(paymentId.toString());
        assertThat(event.path("clientId").asText()).isEqualTo(CLIENT);
        assertThat(event.path("amount").asText()).isEqualTo("125.50");
        assertThat(event.path("currency").asText()).isEqualTo("EUR");
        assertThat(event.path("executionDate").asText()).isEqualTo("2026-12-09");
        assertThat(event.path("correlationId").asText()).isEqualTo("corr-outbox-1");
        // Masked: no full account number leaves the service in an event.
        assertThat(event.path("debtorIban").asText()).isEqualTo("FR76****0115");
        assertThat(event.path("creditorIban").asText()).isEqualTo("DE59****1001");
        assertThat(payload).doesNotContain(TestData.DEBTOR_IBAN, TestData.CREDITOR_IBAN);
    }

    @Test
    void aReplayedRequestWritesNoSecondEvent() {
        service.submit(CLIENT, "key-outbox-2", instruction("125.50"));
        service.submit(CLIENT, "key-outbox-2", instruction("125.50"));

        assertThat(pendingEvents()).isEqualTo(1);
    }

    @Test
    void whenTheEventCannotBeStoredThePaymentIsNotStoredEither() {
        // Stub the spy behind the transactional proxy: stubbing through the proxy would run its
        // "a transaction must exist" check first, outside any transaction.
        OutboxWriter spy = AopTestUtils.getTargetObject(outbox);
        doThrow(new IllegalStateException("outbox table unavailable")).when(spy).paymentCreated(any(), any());

        assertThatThrownBy(() -> service.submit(CLIENT, "key-outbox-3", instruction("125.50")))
                .hasMessageContaining("outbox table unavailable");

        // One transaction: the event failed, so the payment and the idempotency key were rolled back too.
        assertThat(payments.count()).isZero();
        assertThat(idempotency.find(CLIENT, "key-outbox-3")).isEmpty();
        assertThat(pendingEvents()).isZero();
    }

    @Test
    void anEventIsNeverWrittenOutsideATransaction() {
        LocalDate today = LocalDate.of(2026, 12, 9);
        Payment payment = Payment.received(UUID.randomUUID(), CLIENT, instruction("1.00"), today, today, null, MORNING);

        assertThatThrownBy(() -> outbox.paymentCreated(payment, MORNING))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(pendingEvents()).isZero();
    }

    @Test
    void theRelaySendsPendingEventsOldestFirstAndMarksThemPublished() {
        kafkaAcknowledges();
        UUID first = submit("key-relay-1");
        UUID second = submit("key-relay-2");
        UUID third = submit("key-relay-3");
        double publishedBefore = meters.counter("payments.outbox.published").count();

        assertThat(relay.publishPending()).isEqualTo(3);

        // Key = payment id, so every event of one payment lands in the same partition, in order.
        assertThat(sent).extracting(ProducerRecord::key)
                .containsExactly(first.toString(), second.toString(), third.toString());
        ProducerRecord<String, String> record = sent.get(0);
        assertThat(record.topic()).isEqualTo("payments.payment-created");
        assertThat(header(record, OutboxRelay.EVENT_TYPE_HEADER)).isEqualTo("PaymentCreated");
        assertThat(header(record, OutboxRelay.EVENT_ID_HEADER)).isEqualTo(eventIdOf(first));
        assertThat(record.value()).isEqualTo(jdbc.queryForObject(
                "SELECT payload FROM outbox_event WHERE aggregate_id = ?", String.class, first));
        assertThat(pendingEvents()).isZero();
        assertThat(jdbc.queryForList("SELECT attempts FROM outbox_event", Integer.class)).containsOnly(1);
        assertThat(meters.counter("payments.outbox.published").count() - publishedBefore).isEqualTo(3);

        // Published events are not sent again.
        assertThat(relay.publishPending()).isZero();
        assertThat(sent).hasSize(3);
    }

    @Test
    void anEventKafkaDidNotAcknowledgeStaysPendingAndIsSentOnTheNextRun() {
        submit("key-relay-4");
        when(kafka.send(ArgumentMatchers.<ProducerRecord<String, String>>any()))
                .thenReturn(CompletableFuture.failedFuture(new KafkaException("broker not available")));
        double failuresBefore = meters.counter("payments.outbox.publish.failures").count();

        assertThat(relay.publishPending()).isZero();

        Map<String, Object> row = jdbc.queryForMap("SELECT published_at, attempts, last_error FROM outbox_event");
        assertThat(row.get("published_at")).isNull();
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).isEqualTo("KafkaException: broker not available");
        assertThat(meters.counter("payments.outbox.publish.failures").count() - failuresBefore).isEqualTo(1);

        kafkaAcknowledges(); // Kafka is back

        assertThat(relay.publishPending()).isEqualTo(1);
        row = jdbc.queryForMap("SELECT published_at, attempts, last_error FROM outbox_event");
        assertThat(row.get("published_at")).isNotNull();
        assertThat(row.get("attempts")).isEqualTo(2);
        assertThat(row.get("last_error")).isNull();
    }

    @Test
    void whenKafkaCannotBeReachedARunStopsAtTheFirstEventInsteadOfWaitingForEachOne() {
        submit("key-relay-5");
        submit("key-relay-6");
        submit("key-relay-7");
        List<String> tried = new ArrayList<>();
        when(kafka.send(ArgumentMatchers.<ProducerRecord<String, String>>any())).thenAnswer(call -> {
            tried.add(call.<ProducerRecord<String, String>>getArgument(0).key());
            throw new KafkaException("Send failed: topic not present in metadata after 5000 ms");
        });

        assertThat(relay.publishPending()).isZero();

        assertThat(tried).hasSize(1);
        assertThat(pendingEvents()).isEqualTo(3);
        assertThat(jdbc.queryForList("SELECT attempts FROM outbox_event ORDER BY created_at", Integer.class))
                .containsExactly(1, 0, 0);
    }

    @Test
    void anAcknowledgementThatNeverComesCountsAsAFailureAfterTheSendTimeout() {
        submit("key-relay-8");
        when(kafka.send(ArgumentMatchers.<ProducerRecord<String, String>>any())).thenReturn(new CompletableFuture<>());

        long start = System.nanoTime();
        assertThat(relay.publishPending()).isZero();
        long tookMillis = Duration.ofNanos(System.nanoTime() - start).toMillis();

        assertThat(tookMillis).isBetween(250L, 5_000L); // send-timeout is 300 ms in this test
        assertThat(pendingEvents()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_event", String.class))
                .startsWith("TimeoutException");
    }

    private UUID submit(String key) {
        UUID id = service.submit(CLIENT, key, instruction("10.00")).paymentId();
        clock.advance(Duration.ofSeconds(1)); // distinct created_at, so "oldest first" is well defined
        return id;
    }

    private void kafkaAcknowledges() {
        when(kafka.send(ArgumentMatchers.<ProducerRecord<String, String>>any())).thenAnswer(call -> {
            sent.add(call.getArgument(0));
            return CompletableFuture.<SendResult<String, String>>completedFuture(null);
        });
    }

    private int pendingEvents() {
        Integer pending = jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE published_at IS NULL",
                Integer.class);
        return pending == null ? 0 : pending;
    }

    private String eventIdOf(UUID paymentId) {
        return jdbc.queryForObject("SELECT id FROM outbox_event WHERE aggregate_id = ?", UUID.class, paymentId)
                .toString();
    }

    private static String header(ProducerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
