package com.vbank.notification;

public interface NotificationSender {
    void sendEmail(String to, String subject, String body);

    void sendSms(String toMobile, String body);
}
