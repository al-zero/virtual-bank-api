package com.vbank.config;

import java.math.BigDecimal;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String publicBaseUrl,
        Jwt jwt,
        Lockout lockout,
        Activation activation,
        Reset reset,
        RateLimit rateLimit,
        Accounts accounts,
        Pin pin) {

    public record Jwt(String secret, long accessTtlMinutes, long refreshTtlDays) {}

    public record Lockout(int maxAttempts, long lockMinutes) {}

    public record Activation(long emailTokenHours, long smsCodeMinutes, int maxCodeAttempts, int resendPerHour) {}

    public record Reset(long tokenMinutes) {}

    public record RateLimit(int authRequestsPerMinute) {}

    /** The keys of {@code currencies} are the supported currencies; each carries its transfer limits. */
    public record Accounts(String defaultCurrency, Map<String, CurrencyLimits> currencies) {}

    public record CurrencyLimits(BigDecimal perTransferMax, BigDecimal dailyMax) {}

    public record Pin(int maxAttempts, long lockMinutes) {}
}
