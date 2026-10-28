package com.vbank.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String publicBaseUrl,
        Jwt jwt,
        Lockout lockout,
        Activation activation,
        Reset reset,
        RateLimit rateLimit) {

    public record Jwt(String secret, long accessTtlMinutes, long refreshTtlDays) {}

    public record Lockout(int maxAttempts, long lockMinutes) {}

    public record Activation(long emailTokenHours, long smsCodeMinutes, int maxCodeAttempts, int resendPerHour) {}

    public record Reset(long tokenMinutes) {}

    public record RateLimit(int authRequestsPerMinute) {}
}
