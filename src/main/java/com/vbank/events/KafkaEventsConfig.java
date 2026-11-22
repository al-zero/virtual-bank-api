package com.vbank.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Kafka wiring, present only with {@code app.kafka.enabled=true}. Creates a topic per event type plus a
 * {@code <topic>.DLT} dead-letter topic. A consumer that keeps failing is retried with backoff (1 s, 2 s, 4 s,
 * 8 s); after that the record goes to the dead-letter topic and the partition moves on, so one bad event cannot
 * block the rest. Records that can never succeed (bad payload, missing header) go there straight away.
 */
@Configuration
@ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "true")
public class KafkaEventsConfig {
    public static final String DLT_SUFFIX = ".DLT";

    @Bean
    public KafkaAdmin.NewTopics eventTopics(EventsKafkaProperties props) {
        List<NewTopic> topics = new ArrayList<>();
        for (String name : props.topics()) {
            topics.add(TopicBuilder.name(name).partitions(props.partitions()).replicas(1).build());
            topics.add(TopicBuilder.name(name + DLT_SUFFIX).partitions(props.partitions()).replicas(1).build());
        }
        return new KafkaAdmin.NewTopics(topics.toArray(NewTopic[]::new));
    }

    /** Spring Boot plugs this into the listener container factory. */
    @Bean
    public CommonErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> template) {
        return errorHandler(template, 4);
    }

    static DefaultErrorHandler errorHandler(KafkaTemplate<?, ?> template, int retries) {
        ExponentialBackOff backOff = new ExponentialBackOff(1000, 2.0);
        backOff.setMaxAttempts(retries);
        DefaultErrorHandler handler = new DefaultErrorHandler(new DeadLetterPublishingRecoverer(template), backOff);
        handler.addNotRetryableExceptions(IllegalArgumentException.class, JsonProcessingException.class);
        return handler;
    }
}
