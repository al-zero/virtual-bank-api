package com.vbank.events;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.condition.EmbeddedKafkaCondition;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;

/** The relay and the dead-letter path against a real (embedded) broker. */
@EmbeddedKafka(partitions = 1, topics = {"transfer.completed", "payin.completed", "poison", "poison.DLT"})
class OutboxRelayKafkaTest {
    private static final Instant NOW = Instant.parse("2026-11-22T10:00:00Z");
    private static EmbeddedKafkaBroker broker;
    private static KafkaTemplate<String, String> template;

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final EventsKafkaProperties props = new EventsKafkaProperties(true, 1000, 100, 5000, 1, List.of());

    @BeforeAll
    static void setUp() {
        broker = EmbeddedKafkaCondition.getBroker();
        Map<String, Object> p = KafkaTestUtils.producerProps(broker);
        p.put("key.serializer", StringSerializer.class);
        p.put("value.serializer", StringSerializer.class);
        template = new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(p));
    }

    @Test
    void sendsUnpublishedRowsInOrderWithHeadersAndMarksThemPublished() {
        OutboxEvent a = event(11L, "transfer.completed", "TX-1", "{\"amount\":5.00}");
        OutboxEvent b = event(12L, "payin.completed", "TX-2", "{\"amount\":7.50}");
        OutboxEventRepository repo = mock(OutboxEventRepository.class);
        when(repo.findUnpublished(any())).thenReturn(List.of(a, b));

        int sent = new OutboxRelay(repo, template, props, clock).relay();

        assertEquals(2, sent);
        assertEquals(NOW, a.getPublishedAt());
        assertEquals(NOW, b.getPublishedAt());
        verify(repo, times(2)).save(any());

        try (Consumer<String, String> c = consumer("relay-test")) {
            broker.consumeFromEmbeddedTopics(c, "transfer.completed", "payin.completed");
            ConsumerRecords<String, String> records = KafkaTestUtils.getRecords(c, Duration.ofSeconds(10), 2);
            ConsumerRecord<String, String> first = records.records("transfer.completed").iterator().next();
            assertEquals("TX-1", first.key());
            assertEquals("{\"amount\":5.00}", first.value());
            assertEquals("11", header(first, OutboxRelay.EVENT_ID));
            assertEquals("transfer.completed", header(first, OutboxRelay.EVENT_TYPE));
            assertEquals("12", header(records.records("payin.completed").iterator().next(), OutboxRelay.EVENT_ID));
        }
    }

    @Test
    void stopsAtTheFirstFailureSoLaterEventsCannotOvertakeIt() {
        OutboxEvent a = event(1L, "transfer.completed", "A", "{}");
        OutboxEvent b = event(2L, "transfer.completed", "B", "{}");
        OutboxEvent c = event(3L, "transfer.completed", "C", "{}");
        OutboxEventRepository repo = mock(OutboxEventRepository.class);
        when(repo.findUnpublished(any())).thenReturn(List.of(a, b, c));
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> failing = mock(KafkaTemplate.class);
        when(failing.send(any(org.apache.kafka.clients.producer.ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(null))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker down")));

        int sent = new OutboxRelay(repo, failing, props, clock).relay();

        assertEquals(1, sent);
        assertEquals(NOW, a.getPublishedAt());
        assertNull(b.getPublishedAt());
        assertNull(c.getPublishedAt());
        verify(failing, times(2)).send(any(org.apache.kafka.clients.producer.ProducerRecord.class));
        verify(repo, times(1)).save(a);
    }

    @Test
    void aRecordThatKeepsFailingIsRetriedThenSentToTheDeadLetterTopic() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        List<String> handled = new ArrayList<>();
        ContainerProperties cp = new ContainerProperties("poison");
        cp.setGroupId("dlt-test");
        cp.setMessageListener((MessageListener<String, String>) r -> {
            if ("bad".equals(r.value())) {
                attempts.incrementAndGet();
                throw new IllegalStateException("mail gateway down");
            }
            handled.add(r.value());
        });
        Map<String, Object> cprops = KafkaTestUtils.consumerProps("dlt-test", "false", broker);
        cprops.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        cprops.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        cprops.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        KafkaMessageListenerContainer<String, String> container =
                new KafkaMessageListenerContainer<>(new DefaultKafkaConsumerFactory<>(cprops), cp);
        container.setCommonErrorHandler(KafkaEventsConfig.errorHandler(template, 1));
        container.start();
        try {
            template.send("poison", "k", "bad").get();
            template.send("poison", "k", "good").get();

            try (Consumer<String, String> c = consumer("dlt-reader")) {
                broker.consumeFromAnEmbeddedTopic(c, "poison.DLT");
                ConsumerRecord<String, String> dead = KafkaTestUtils.getSingleRecord(c, "poison.DLT", Duration.ofSeconds(20));
                assertEquals("bad", dead.value());
                assertNotNull(dead.headers().lastHeader("kafka_dlt-exception-message"));
            }
            long deadline = System.currentTimeMillis() + 10_000;
            while (handled.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(List.of("good"), handled, "the partition moves on after the bad record");
            assertEquals(2, attempts.get(), "one try plus one retry");
        } finally {
            container.stop();
        }
    }

    private static Consumer<String, String> consumer(String group) {
        Map<String, Object> p = KafkaTestUtils.consumerProps(group, "false", broker);
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return new DefaultKafkaConsumerFactory<>(p, new StringDeserializer(), new StringDeserializer()).createConsumer();
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        return new String(r.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }

    private static OutboxEvent event(Long id, String type, String aggregate, String payload) {
        OutboxEvent e = new OutboxEvent();
        e.setId(id);
        e.setEventType(type);
        e.setAggregateId(aggregate);
        e.setPayload(payload);
        e.setCreatedAt(NOW);
        return e;
    }
}
