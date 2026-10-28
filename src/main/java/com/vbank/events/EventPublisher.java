package com.vbank.events;

/**
 * Publishes domain events. Phase 1 writes them to the outbox table only; in phase 4 a relay
 * reads unpublished rows and sends them to Kafka. Callers never change.
 */
public interface EventPublisher {
    void publish(String eventType, String aggregateId, Object payload);
}
