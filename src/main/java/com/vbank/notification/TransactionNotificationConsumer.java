package com.vbank.notification;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vbank.common.Names;
import com.vbank.events.OutboxRelay;
import com.vbank.events.ProcessedEvent;
import com.vbank.events.ProcessedEventRepository;
import com.vbank.rail.PaymentRails;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Debit and credit notifications, driven by the ledger's events on Kafka. Each event id is handled once: the
 * {@code processed_events} row and the decision to notify commit together, so a redelivered event is skipped.
 * A failure (e.g. the mail gateway is down) rolls back and Kafka retries; see {@code KafkaEventsConfig}.
 */
@Component
@ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "true")
public class TransactionNotificationConsumer {
    static final String CONSUMER = "transaction-notifications";
    private static final Logger log = LoggerFactory.getLogger(TransactionNotificationConsumer.class);

    private final ProcessedEventRepository processed;
    private final UserRepository users;
    private final PaymentRails rails;
    private final NotificationSender sender;
    private final ObjectMapper mapper;
    private final Clock clock;

    public TransactionNotificationConsumer(ProcessedEventRepository processed, UserRepository users,
                                           PaymentRails rails, NotificationSender sender,
                                           ObjectMapper mapper, Clock clock) {
        this.processed = processed;
        this.users = users;
        this.rails = rails;
        this.sender = sender;
        this.mapper = mapper;
        this.clock = clock;
    }

    @KafkaListener(groupId = CONSUMER,
            topics = {"transfer.completed", "payin.completed", "payout.completed", "payout.failed"})
    @Transactional
    public void onEvent(@Payload String payload,
                        @Header(KafkaHeaders.RECEIVED_TOPIC) String topic,
                        @Header(name = OutboxRelay.EVENT_ID, required = false) String eventIdHeader)
            throws JsonProcessingException {
        Long eventId = eventId(eventIdHeader);
        if (processed.existsByConsumerAndEventId(CONSUMER, eventId)) {
            log.debug("Event {} already handled, skipping", eventId);
            return;
        }
        JsonNode p = mapper.readTree(payload);
        switch (topic) {
            case "transfer.completed" -> transfer(p);
            case "payin.completed" -> notify(p.path("userId"), "Money added",
                    amount(p) + " was added to your account from " + rail(p) + ".");
            case "payout.completed" -> notify(p.path("userId"), "Withdrawal sent",
                    amount(p) + " was sent to your " + rail(p) + ".");
            case "payout.failed" -> notify(p.path("userId"), "Withdrawal returned",
                    "Your withdrawal of " + amount(p) + " to " + rail(p)
                            + " did not go through. The money is back in your account.");
            default -> throw new IllegalArgumentException("Unexpected topic " + topic);
        }
        processed.save(new ProcessedEvent(CONSUMER, eventId, clock.instant()));
    }

    private void transfer(JsonNode p) {
        User from = user(p.path("fromUserId"));
        User to = user(p.path("toUserId"));
        String ref = p.path("reference").asText();
        sender.sendEmail(from.getEmail(), "Money sent",
                "You sent " + amount(p) + " to " + Names.mask(to.getFullName()) + " (reference " + ref + ")");
        sender.sendEmail(to.getEmail(), "Money received",
                "You received " + amount(p) + " from " + Names.mask(from.getFullName()) + " (reference " + ref + ")");
    }

    private void notify(JsonNode userId, String subject, String body) {
        sender.sendEmail(user(userId).getEmail(), subject, body);
    }

    private User user(JsonNode id) {
        if (!id.canConvertToLong()) {
            throw new IllegalArgumentException("Event has no user id");
        }
        return users.findById(id.asLong())
                .orElseThrow(() -> new IllegalArgumentException("Unknown user " + id.asLong()));
    }

    private String rail(JsonNode p) {
        String code = p.path("rail").asText();
        return rails.displayName(code).orElse(code);
    }

    private static String amount(JsonNode p) {
        BigDecimal a = new BigDecimal(p.path("amount").asText("0")).setScale(2, RoundingMode.HALF_UP);
        return a.toPlainString() + " " + p.path("currency").asText();
    }

    private static Long eventId(String header) {
        try {
            return Long.valueOf(header);
        } catch (NumberFormatException | NullPointerException e) {
            throw new IllegalArgumentException("Missing or bad " + OutboxRelay.EVENT_ID + " header: " + header);
        }
    }
}
