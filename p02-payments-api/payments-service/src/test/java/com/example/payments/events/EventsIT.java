package com.example.payments.events;

import com.example.ledger.model.Money;
import com.example.payments.api.CorrelationIdFilter;
import com.example.payments.api.PaymentController;
import com.example.payments.config.DemoData;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentInstruction.Party;
import com.example.payments.processing.PaymentService;
import com.example.payments.support.AbstractIntegrationIT;
import com.example.payments.support.TestData;
import com.example.payments.support.TestIssuer;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static com.example.payments.support.TestData.validRequest;
import static com.example.payments.support.TestData.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Events end to end, with a real Kafka: API → outbox → relay → Kafka → consumer → daily totals. Shows that
 * an event sent twice is counted once, that a message the consumer cannot read goes to the dead-letter
 * topic without blocking the ones behind it, and that two relays running at once send every event once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("demo")
class EventsIT extends AbstractIntegrationIT {

    static final String TOPIC = "payments.payment-created";
    static final String DEAD_LETTERS = TOPIC + ".DLT";
    /** The business date of every payment made here (the ITs' business clock). */
    static final LocalDate TODAY = LocalDate.of(2026, 12, 9);
    static final Duration PATIENCE = Duration.ofSeconds(30);

    @LocalServerPort
    int port;
    @Autowired
    PaymentService service;
    @Autowired
    OutboxRelay relay;
    @Autowired
    KafkaListenerEndpointRegistry listeners;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MeterRegistry meters;
    @Autowired
    ObjectMapper json;

    private final HttpClient http = HttpClient.newHttpClient();
    private final String token = TestIssuer.shared().token(TestIssuer.WRITER, TestIssuer.READ_WRITE);

    @BeforeEach
    void onlyThisTestsEventsTravel() {
        // The other IT classes share this database and left their events in the outbox: the relay would send
        // them all. They are not part of these tests, so they are marked as sent without being sent.
        jdbc.update("UPDATE outbox_event SET published_at = now() WHERE published_at IS NULL");
        MessageListenerContainer consumer = listeners.getListenerContainer("daily-totals");
        assertThat(consumer).isNotNull();
        if (!consumer.isRunning()) {
            consumer.start(); // consumers are off by default in ITs (see AbstractIntegrationIT)
        }
    }

    @Test
    void aPaymentTravelsFromTheApiThroughTheOutboxAndKafkaIntoTheDailyTotals() throws Exception {
        Totals before = totals(TODAY);
        String correlationId = "events-it-" + UUID.randomUUID().toString().substring(0, 8);

        HttpResponse<String> created = post(with(with(validRequest(), "debtor.iban", DemoData.frenchIban(32)),
                "instructedAmount.value", "12.34").toString(), correlationId);

        assertThat(created.statusCode()).isEqualTo(201);
        UUID paymentId = UUID.fromString(json.readTree(created.body()).path("paymentId").asText());
        UUID eventId = eventIdOf(paymentId);
        assertThat(isPublished(eventId)).isFalse(); // stored with the payment, not sent yet

        assertThat(relay.publishPending()).isEqualTo(1);

        assertThat(isPublished(eventId)).isTrue();
        ConsumerRecord<String, String> record = read(TOPIC, withEventId(eventId), 1).get(0);
        assertThat(record.key()).isEqualTo(paymentId.toString());
        assertThat(header(record, OutboxRelay.EVENT_TYPE_HEADER)).isEqualTo("PaymentCreated");
        JsonNode event = json.readTree(record.value());
        assertThat(event.path("amount").asText()).isEqualTo("12.34");
        assertThat(event.path("correlationId").asText()).isEqualTo(correlationId);
        assertThat(event.path("debtorIban").asText()).isEqualTo(Iban.mask(DemoData.frenchIban(32)));
        assertThat(record.value()).doesNotContain(DemoData.frenchIban(32), TestData.CREDITOR_IBAN);

        await().atMost(PATIENCE).until(() -> isCounted(eventId));
        Totals after = totals(TODAY);
        assertThat(after.count() - before.count()).isEqualTo(1);
        assertThat(after.amount().subtract(before.amount())).isEqualByComparingTo("12.34");
    }

    @Test
    void anEventThatReachesKafkaTwiceIsCountedOnce() throws Exception {
        UUID paymentId = service.submit(TestIssuer.WRITER, "events-dup-" + UUID.randomUUID(), payment("3.00"))
                .paymentId();
        UUID eventId = eventIdOf(paymentId);
        Totals before = totals(TODAY);
        double duplicates = consumed("duplicate");

        assertThat(relay.publishPending()).isEqualTo(1);
        // The relay stopped after Kafka acknowledged the event but before its "published" mark was committed.
        // After the restart the event is still pending, so it is sent again: at-least-once delivery.
        jdbc.update("UPDATE outbox_event SET published_at = NULL WHERE id = ?", eventId);
        assertThat(relay.publishPending()).isEqualTo(1);

        assertThat(read(TOPIC, withEventId(eventId), 2)).hasSize(2);
        await().atMost(PATIENCE).until(() -> consumed("duplicate") - duplicates >= 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE event_id = ?", Long.class, eventId))
                .isEqualTo(1);
        Totals after = totals(TODAY);
        assertThat(after.count() - before.count()).isEqualTo(1);
        assertThat(after.amount().subtract(before.amount())).isEqualByComparingTo("3.00");
        System.out.printf("RESULT duplicate delivery: event %s on Kafka 2 times, counted %d time(s), "
                + "duplicates ignored %.0f%n", eventId, after.count() - before.count(), consumed("duplicate") - duplicates);
    }

    @Test
    void aMessageThatIsNotAnEventGoesToTheDeadLetterTopicAndDoesNotBlockTheNextOne() throws Exception {
        // Same key, so the same partition: the valid event waits behind the poison message.
        String key = "poison-" + UUID.randomUUID();
        LocalDate day = LocalDate.of(2031, 2, 3);
        UUID eventId = UUID.randomUUID();

        kafka.send(TOPIC, key, "this is not an event").get(10, TimeUnit.SECONDS);
        kafka.send(TOPIC, key, event(eventId, "5.00", day)).get(10, TimeUnit.SECONDS);

        ConsumerRecord<String, String> dead = read(DEAD_LETTERS, r -> key.equals(r.key()), 1).get(0);
        assertThat(dead.value()).isEqualTo("this is not an event");
        assertThat(header(dead, "kafka_dlt-original-topic")).isEqualTo(TOPIC);
        // The listener's own exception, inside Spring's ListenerExecutionFailedException wrapper.
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).endsWith("JsonParseException");
        await().atMost(PATIENCE).until(() -> isCounted(eventId));
        assertThat(totals(day).count()).isEqualTo(1);
        long offset = ByteBuffer.wrap(dead.headers().lastHeader("kafka_dlt-original-offset").value()).getLong();
        System.out.printf("RESULT dead letter: unreadable message (offset %d of %s) moved to %s, cause %s; "
                + "the valid event behind it on the same partition was counted%n", offset, TOPIC, DEAD_LETTERS,
                header(dead, "kafka_dlt-exception-cause-fqcn"));
    }

    @Test
    void twoRelaysRunningAtOnceSendEveryEventExactlyOnce() throws Exception {
        LocalDate day = LocalDate.of(2031, 3, 4);
        int events = 300;
        List<UUID> ids = new ArrayList<>();
        List<Object[]> rows = new ArrayList<>();
        Instant created = Instant.parse("2026-12-09T09:00:00Z");
        for (int i = 0; i < events; i++) {
            UUID id = UUID.randomUUID();
            ids.add(id);
            rows.add(new Object[]{id, UUID.randomUUID(), TOPIC, event(id, "1.00", day),
                    Timestamp.from(created.plusMillis(i))});
        }
        jdbc.batchUpdate("""
                INSERT INTO outbox_event (id, aggregate_id, event_type, topic, payload, created_at)
                VALUES (?, ?, 'PaymentCreated', ?, ?, ?)""", rows);

        // Two relays (two servers, or two scheduler threads) start at the same instant.
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<Integer> relayUntilEmpty = () -> {
            together.await();
            int sent = 0;
            for (int n = relay.publishPending(); n > 0; n = relay.publishPending()) {
                sent += n;
            }
            return sent;
        };
        ExecutorService servers = Executors.newFixedThreadPool(2);
        Future<Integer> a = servers.submit(relayUntilEmpty);
        Future<Integer> b = servers.submit(relayUntilEmpty);
        int sentByA = a.get(60, TimeUnit.SECONDS);
        int sentByB = b.get(60, TimeUnit.SECONDS);
        servers.shutdown();

        assertThat(sentByA + sentByB).isEqualTo(events);
        Set<String> wanted = ids.stream().map(UUID::toString).collect(Collectors.toSet());
        List<ConsumerRecord<String, String>> onKafka = read(TOPIC, r -> wanted.contains(header(r, "eventId")), events);
        Map<String, Long> copies = onKafka.stream()
                .collect(Collectors.groupingBy(r -> header(r, "eventId"), Collectors.counting()));
        assertThat(copies).hasSize(events);
        assertThat(copies.values()).containsOnly(1L);
        await().atMost(PATIENCE).until(() -> totals(day).count() == events);
        System.out.printf("RESULT outbox relay race: 2 relays, %d events -> relay A sent %d, relay B sent %d; "
                + "on Kafka %d records for %d events (0 duplicates); daily totals count %d%n",
                events, sentByA, sentByB, onKafka.size(), copies.size(), totals(day).count());
    }

    private HttpResponse<String> post(String body, String correlationId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/payments"))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header(PaymentController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                .header(CorrelationIdFilter.HEADER, correlationId)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static PaymentInstruction payment(String amount) {
        return new PaymentInstruction(
                new Party("Demo Customer", Iban.parse(DemoData.frenchIban(32)), new Bic(TestData.DEBTOR_BIC)),
                new Party("Bob Schmidt", Iban.parse(TestData.CREDITOR_IBAN), new Bic(TestData.CREDITOR_BIC)),
                Money.of(amount, "EUR"), "events test", null);
    }

    private String event(UUID eventId, String amount, LocalDate executionDate) throws Exception {
        return json.writeValueAsString(new PaymentCreated(eventId, PaymentCreated.TYPE, PaymentCreated.SCHEMA_VERSION,
                Instant.parse("2026-12-09T09:00:00Z"), UUID.randomUUID(), TestIssuer.WRITER, amount, "EUR",
                executionDate, "FR76****0115", "DE59****1001", "events-it"));
    }

    /**
     * Reads a topic from the beginning, the way any new consumer would, and returns the records that match.
     * Once {@code expected} have arrived it keeps reading one more second, so a duplicate would show up too.
     */
    private List<ConsumerRecord<String, String>> read(String topic, Predicate<ConsumerRecord<String, String>> wanted,
                                                      int expected) {
        Map<String, Object> settings = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(settings)) {
            // assign + seek, no consumer group: nothing to coordinate, and the reader leaves no trace.
            List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                    .map(p -> new TopicPartition(topic, p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Instant giveUp = Instant.now().plus(PATIENCE);
            Instant stop = giveUp;
            while (Instant.now().isBefore(stop)) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200))) {
                    if (wanted.test(record)) {
                        found.add(record);
                    }
                }
                if (stop == giveUp && found.size() >= expected) {
                    stop = Instant.now().plusSeconds(1);
                }
            }
        }
        return found;
    }

    private static Predicate<ConsumerRecord<String, String>> withEventId(UUID eventId) {
        return record -> eventId.toString().equals(header(record, OutboxRelay.EVENT_ID_HEADER));
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private UUID eventIdOf(UUID paymentId) {
        return jdbc.queryForObject("SELECT id FROM outbox_event WHERE aggregate_id = ?", UUID.class, paymentId);
    }

    private boolean isPublished(UUID eventId) {
        return jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_event WHERE id = ?", Boolean.class,
                eventId);
    }

    private boolean isCounted(UUID eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE event_id = ?", Long.class, eventId) > 0;
    }

    private double consumed(String result) {
        return meters.counter("payments.events.consumed", "result", result).count();
    }

    private Totals totals(LocalDate day) {
        return jdbc.query("SELECT payment_count, total_amount FROM payment_daily_totals"
                        + " WHERE execution_date = ? AND currency = 'EUR'",
                rs -> rs.next() ? new Totals(rs.getLong(1), rs.getBigDecimal(2)) : new Totals(0, BigDecimal.ZERO), day);
    }

    record Totals(long count, BigDecimal amount) {
    }
}
