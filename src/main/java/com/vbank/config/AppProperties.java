package com.vbank.config;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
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
        Pin pin,
        Rails rails,
        Clients clients,
        Operators operators) {

    public record Jwt(String secret, long accessTtlMinutes, long refreshTtlDays) {}

    public record Lockout(int maxAttempts, long lockMinutes) {}

    public record Activation(long emailTokenHours, long smsCodeMinutes, int maxCodeAttempts, int resendPerHour) {}

    public record Reset(long tokenMinutes) {}

    public record RateLimit(int authRequestsPerMinute) {}

    /** The keys of {@code currencies} are the supported currencies; each carries its transfer limits. */
    public record Accounts(String defaultCurrency, Map<String, CurrencyLimits> currencies) {}

    public record CurrencyLimits(BigDecimal perTransferMax, BigDecimal dailyMax) {}

    public record Pin(int maxAttempts, long lockMinutes) {}

    /** People who run the bank: they can see operator views such as the bank's PayPal account. */
    public record Operators(java.util.List<String> emails) {}

    /**
     * Where users go back to after paying at a provider. Only these configured targets are ever used, so a
     * redirect can never be pointed somewhere else by a request.
     *
     * @param webUrl          the web portal, e.g. http://localhost:4300
     * @param mobileApiBaseUrl how the phone reaches this API; the provider sends the phone's browser here first
     *                        (http://10.0.2.2:8080 on the Android emulator)
     * @param mobileDeepLink  opens the mobile app on a top-up; the top-up id is appended
     */
    public record Clients(String webUrl, String mobileApiBaseUrl, String mobileDeepLink) {}

    /** External payment rails. Each one is switched on with its own {@code enabled} flag. */
    public record Rails(PayPal paypal, SimulatedPayout simulatedPayout, EcoCash ecocash) {}

    /**
     * EcoCash (developers.ecocash.co.zw). Two credential sets: Online Payments (top-ups, HTTP Basic) and the
     * service API used for Merchant to Subscriber payouts and lookups (X-Client-Id/X-Client-Secret headers plus a
     * channel user whose password is sent encrypted; the API Console shows the encrypted value).
     *
     * @param paymentsUrl e.g. https://developers.ecocash.co.zw/sandbox/payment/v1
     * @param serviceUrl  e.g. https://developers.ecocash.co.zw/api/serviceRequest
     * @param merchantPin the merchant's PIN; in the sandbox it picks the outcome (0000 succeeds)
     */
    public record EcoCash(boolean enabled, String paymentsUrl, String paymentsUsername, String paymentsPassword,
                          String merchantCode, String merchantPin, String merchantNumber, String merchantName,
                          String superMerchantName, String terminalId, String location,
                          String serviceUrl, String clientId, String clientSecret, String apiUsername,
                          String apiPasswordEncrypted, String channelCode, String walletId, Set<String> currencies) {}

    /**
     * T39: a clearly labelled payout for rails that cannot send money out (EcoCash, Square, ...). The ledger moves
     * the money out exactly like a real payout, but nothing reaches the destination.
     */
    public record SimulatedPayout(boolean enabled, Set<String> currencies) {}

    /**
     * @param baseUrl    https://api-m.sandbox.paypal.com for the sandbox, https://api-m.paypal.com for live
     * @param webhookId  the id PayPal shows for the webhook registered in the developer dashboard
     * @param currencies currencies offered through PayPal (it does not support ZWG)
     */
    public record PayPal(boolean enabled, String baseUrl, String clientId, String clientSecret, String webhookId,
                         Set<String> currencies, String brandName) {}
}
