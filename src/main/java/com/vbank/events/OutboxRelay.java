package com.vbank.events;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends outbox rows to Kafka, oldest first. A row is marked published only after the broker acknowledged it, so
 * an event is never lost; a crash between the two sends it again (at least once). Consumers skip repeats by the
 * {@value #EVENT_ID} header, which is the row's id.
 *
 * <p>The topic is the event type and the key is the aggregate id, so events about one user or transfer stay in
 * order on one partition. When a send fails the pass stops there and the next pass starts from the same row, so
 * a later event never overtakes an earlier one. Kafka never carries the money movement itself: by the time a row
 * exists, the ledger has already committed it.
 *
 * <p>One relay per database: with several API instances, run it on one of them (or add row locking).
 */
@Component
@ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "true")
public class OutboxRelay {
    public static final String EVENT_ID = "event-id";
    public static final String EVENT_TYPE = "event-type";
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxEventRepository outbox;
    private final KafkaTemplate<String, String> kafka;
    private final EventsKafkaProperties props;
    private final Clock clock;

    public OutboxRelay(OutboxEventRepository outbox, KafkaTemplate<String, String> kafka,
                       EventsKafkaProperties props, Clock clock) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.kafka.relay-interval-ms:1000}", initialDelay = 5000)
    public void scheduled() {
        relay();
    }

    /** One pass. Returns how many events were published. */
    public int relay() {
        List<OutboxEvent> batch = outbox.findUnpublished(org.springframework.data.domain.PageRequest.of(0, props.batchSize()));
        int sent = 0;
        for (OutboxEvent e : batch) {
            try {
                kafka.send(record(e)).get(props.sendTimeoutMs(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return sent;
            } catch (Exception ex) {
                log.warn("Outbox event {} ({}) not sent, will retry: {}", e.getId(), e.getEventType(), ex.toString());
                return sent;
            }
            e.setPublishedAt(clock.instant());
            outbox.save(e);
            sent++;
        }
        return sent;
    }

    static ProducerRecord<String, String> record(OutboxEvent e) {
        ProducerRecord<String, String> r = new ProducerRecord<>(e.getEventType(), e.getAggregateId(), e.getPayload());
        r.headers().add(EVENT_ID, String.valueOf(e.getId()).getBytes(StandardCharsets.UTF_8));
        r.headers().add(EVENT_TYPE, e.getEventType().getBytes(StandardCharsets.UTF_8));
        return r;
    }
}
