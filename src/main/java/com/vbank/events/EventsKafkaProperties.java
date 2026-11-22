package com.vbank.events;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * T38: the outbox relay to Kafka. Off by default, so the API runs without a broker; events then stay in
 * {@code outbox_events} until it is switched on, and are sent in order from there.
 *
 * @param enabled        relay outbox rows to Kafka and run the consumers
 * @param relayIntervalMs pause between relay passes
 * @param batchSize      rows read per pass
 * @param sendTimeoutMs  how long to wait for the broker to acknowledge one event
 * @param partitions     partitions for the topics the app creates (dead-letter topics get the same)
 * @param topics         event types to create topics for; the topic name is the event type
 */
@ConfigurationProperties(prefix = "app.kafka")
public record EventsKafkaProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("1000") long relayIntervalMs,
        @DefaultValue("100") int batchSize,
        @DefaultValue("10000") long sendTimeoutMs,
        @DefaultValue("3") int partitions,
        @DefaultValue List<String> topics) {}
