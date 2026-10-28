package com.vbank.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Development sender: prints messages to the log. Swap for a real SMTP / SMS gateway
 * implementation of NotificationSender without touching the auth code.
 */
@Component
public class ConsoleNotificationSender implements NotificationSender {
    private static final Logger log = LoggerFactory.getLogger(ConsoleNotificationSender.class);

    @Override
    public void sendEmail(String to, String subject, String body) {
        log.info("\n=== EMAIL to {} ===\nSubject: {}\n{}\n===================", to, subject, body);
    }

    @Override
    public void sendSms(String toMobile, String body) {
        log.info("\n=== SMS to {} ===\n{}\n=================", toMobile, body);
    }
}
