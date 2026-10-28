package com.vbank.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.stereotype.Component;

/** Saves the event in the same transaction as the business change, so the two succeed or fail together. */
@Component
public class OutboxEventPublisher implements EventPublisher {
    private final OutboxEventRepository repo;
    private final ObjectMapper mapper;
    private final Clock clock;

    public OutboxEventPublisher(OutboxEventRepository repo, ObjectMapper mapper, Clock clock) {
        this.repo = repo;
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public void publish(String eventType, String aggregateId, Object payload) {
        OutboxEvent e = new OutboxEvent();
        e.setEventType(eventType);
        e.setAggregateId(aggregateId);
        try {
            e.setPayload(mapper.writeValueAsString(payload));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialise event " + eventType, ex);
        }
        e.setCreatedAt(clock.instant());
        repo.save(e);
    }
}
