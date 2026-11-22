package com.vbank.notification;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vbank.events.ProcessedEvent;
import com.vbank.events.ProcessedEventRepository;
import com.vbank.rail.PaymentRails;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TransactionNotificationConsumerTest {
    private final ProcessedEventRepository processed = mock(ProcessedEventRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PaymentRails rails = mock(PaymentRails.class);
    private final NotificationSender sender = mock(NotificationSender.class);
    private TransactionNotificationConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new TransactionNotificationConsumer(processed, users, rails, sender, new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-11-22T10:00:00Z"), ZoneOffset.UTC));
        when(users.findById(1L)).thenReturn(Optional.of(user(1L, "Bob Smith", "bob@example.com")));
        when(users.findById(2L)).thenReturn(Optional.of(user(2L, "Alice Tembo", "alice@example.com")));
        when(rails.displayName("PAYPAL")).thenReturn(Optional.of("PayPal"));
    }

    @Test
    void transferNotifiesBothSidesAndRecordsTheEvent() throws Exception {
        consumer.onEvent("{\"reference\":\"TX-9\",\"fromUserId\":1,\"toUserId\":2,\"amount\":10,\"currency\":\"USD\"}",
                "transfer.completed", "42");

        verify(sender).sendEmail("bob@example.com", "Money sent", "You sent 10.00 USD to Alice T. (reference TX-9)");
        verify(sender).sendEmail("alice@example.com", "Money received", "You received 10.00 USD from Bob S. (reference TX-9)");
        ArgumentCaptor<ProcessedEvent> saved = ArgumentCaptor.forClass(ProcessedEvent.class);
        verify(processed).save(saved.capture());
        assertEquals(42L, saved.getValue().getEventId());
        assertEquals(TransactionNotificationConsumer.CONSUMER, saved.getValue().getConsumer());
    }

    @Test
    void aRedeliveredEventIsSkipped() throws Exception {
        when(processed.existsByConsumerAndEventId(TransactionNotificationConsumer.CONSUMER, 42L)).thenReturn(true);

        consumer.onEvent("{\"userId\":1,\"amount\":5,\"currency\":\"USD\",\"rail\":\"PAYPAL\"}", "payin.completed", "42");

        verifyNoInteractions(sender);
        verify(processed, never()).save(any());
    }

    @Test
    void payInAndPayoutMessagesNameTheRail() throws Exception {
        consumer.onEvent("{\"userId\":1,\"amount\":5.5,\"currency\":\"USD\",\"rail\":\"PAYPAL\"}", "payin.completed", "1");
        consumer.onEvent("{\"userId\":1,\"amount\":3,\"currency\":\"USD\",\"rail\":\"ECOCASH\"}", "payout.failed", "2");

        verify(sender).sendEmail("bob@example.com", "Money added", "5.50 USD was added to your account from PayPal.");
        verify(sender).sendEmail("bob@example.com", "Withdrawal returned",
                "Your withdrawal of 3.00 USD to ECOCASH did not go through. The money is back in your account.");
    }

    @Test
    void aMissingEventIdIsRejectedWithoutRetrying() {
        assertThrows(IllegalArgumentException.class,
                () -> consumer.onEvent("{\"userId\":1}", "payin.completed", null));
        verifyNoInteractions(sender);
    }

    @Test
    void aFailedSendIsNotRecordedSoKafkaRetriesIt() {
        doThrow(new IllegalStateException("smtp down")).when(sender).sendEmail(any(), any(), any());

        assertThrows(IllegalStateException.class, () -> consumer.onEvent(
                "{\"userId\":1,\"amount\":5,\"currency\":\"USD\",\"rail\":\"PAYPAL\"}", "payout.completed", "7"));
        verify(processed, never()).save(any());
    }

    private static User user(Long id, String name, String email) {
        User u = new User();
        u.setId(id);
        u.setFullName(name);
        u.setEmail(email);
        return u;
    }
}
