package com.vbank.rail.ziina;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.rail.PaymentRailAdapter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Currency;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Ziina (UAE) through its Payment Intent API: the customer pays on Ziina's hosted page and comes back to us.
 * There is no separate capture step; "capturing" reads the intent and credits it once Ziina says completed.
 *
 * <p>Top-up only. Ziina's Transfer API pays other Ziina users (by ziiname), not banks or wallets, and has no test
 * mode, so withdrawals from an AED account use the clearly labelled simulated payout for now.
 *
 * <p>Docs: docs.ziina.com/api-reference/payment-intent and /webhook (read 2026-12-01).
 */
@Component
@ConditionalOnProperty(name = "app.rails.ziina.enabled", havingValue = "true")
public class ZiinaAdapter implements PaymentRailAdapter {
    private static final Logger log = LoggerFactory.getLogger(ZiinaAdapter.class);

    static final String SIGNATURE_HEADER = "x-hmac-signature";
    /** Ziina swaps this for the intent id in success_url and cancel_url. */
    static final String ID_PLACEHOLDER = "{PAYMENT_INTENT_ID}";
    /** Ziina's documented minimum payment. */
    static final BigDecimal MINIMUM_AED = new BigDecimal("2.00");

    private final AppProperties.Ziina config;
    private final RestClient http;
    private final ObjectMapper mapper;

    public ZiinaAdapter(AppProperties props, RestClient.Builder builder, ObjectMapper mapper) {
        this.config = props.rails().ziina();
        if (isBlank(config.apiKey())) {
            throw new IllegalStateException("app.rails.ziina is enabled but ZIINA_API_KEY is not set");
        }
        this.http = builder.baseUrl(config.baseUrl()).build();
        this.mapper = mapper;
    }

    @Override
    public String code() {
        return "ZIINA";
    }

    @Override
    public String displayName() {
        return "Ziina";
    }

    @Override
    public boolean canPayIn() {
        return true;
    }

    @Override
    public boolean canPayOut() {
        return false;
    }

    @Override
    public Set<String> currencies() {
        return config.currencies() == null || config.currencies().isEmpty() ? Set.of("AED") : config.currencies();
    }

    @Override
    public Optional<BigDecimal> minimumPayIn(String currency) {
        return "AED".equals(currency) ? Optional.of(MINIMUM_AED) : Optional.empty();
    }

    // ------------------------------------------------------------------ pay-in

    @Override
    public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", minorUnits(amount));
        body.put("currency_code", amount.currency());
        body.put("message", "Top up your Virtual Bank account");
        // Our return handler reads ?token=, the same parameter PayPal uses.
        body.put("success_url", withToken(returnUrl));
        // A failed payment comes back to the return page too, which reads the intent and reports the failure.
        body.put("failure_url", withToken(returnUrl));
        body.put("cancel_url", withToken(cancelUrl));
        body.put("test", config.test());
        // No idempotency key is documented for creating an intent. A retry after a timeout can leave an unused
        // intent at Ziina, which takes no money; our own Idempotency-Key stops a second top-up on our side.

        JsonNode intent = call(() -> http.post().uri("/payment_intent")
                .header("Authorization", "Bearer " + config.apiKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class), "start the payment");

        String id = intent.path("id").asText(null);
        String redirect = intent.path("redirect_url").asText(null);
        if (isBlank(id) || isBlank(redirect)) {
            throw unavailable("Ziina did not return a payment page (request " + requestId + ")");
        }
        log.info("Ziina payment intent {} created for {}", id, requestId);
        return new PayInSession(id, redirect);
    }

    @Override
    public CaptureResult capturePayIn(String intentId, Money expected) {
        JsonNode intent = call(() -> http.get().uri("/payment_intent/{id}", intentId)
                .header("Authorization", "Bearer " + config.apiKey())
                .retrieve()
                .body(JsonNode.class), "read the payment");
        return toCaptureResult(intent);
    }

    CaptureResult toCaptureResult(JsonNode intent) {
        String id = intent.path("id").asText(null);
        String status = intent.path("status").asText("");
        return switch (status) {
            case "completed" -> new CaptureResult(CaptureStatus.COMPLETED, id, money(intent), null);
            case "failed" -> new CaptureResult(CaptureStatus.FAILED, id, null, failureReason(intent));
            case "canceled" -> new CaptureResult(CaptureStatus.FAILED, id, null, "Cancelled at Ziina");
            // requires_payment_instrument, requires_user_action (3-D Secure), pending: not decided yet.
            default -> new CaptureResult(CaptureStatus.PENDING, id, null, null);
        };
    }

    // ------------------------------------------------------------------ webhooks

    /**
     * Ziina signs the body with the secret given when the webhook was registered: hex HMAC-SHA256 in
     * X-Hmac-Signature. Only payment_intent.status.updated is acted on.
     */
    @Override
    public Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody) {
        if (isBlank(config.webhookSecret())) {
            throw new WebhookRejectedException("ZIINA_WEBHOOK_SECRET is not configured");
        }
        String signature = null;
        for (Map.Entry<String, String> h : headers.entrySet()) {
            if (SIGNATURE_HEADER.equalsIgnoreCase(h.getKey())) {
                signature = h.getValue();
            }
        }
        if (isBlank(signature)) {
            throw new WebhookRejectedException("Missing header X-Hmac-Signature");
        }
        byte[] expected = hmac(config.webhookSecret(), rawBody).getBytes(StandardCharsets.US_ASCII);
        byte[] given = signature.trim().toLowerCase().getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expected, given)) {
            throw new WebhookRejectedException("Ziina signature does not match");
        }

        JsonNode event = parse(rawBody);
        if (!"payment_intent.status.updated".equals(event.path("event").asText())) {
            return Optional.empty();
        }
        JsonNode intent = event.path("data");
        String id = intent.path("id").asText(null);
        String status = intent.path("status").asText("");
        if (isBlank(id)) {
            return Optional.empty();
        }
        // Ziina sends no event id; the intent and its status identify the change, so a redelivery is ignored.
        String eventId = "ziina-" + id + "-" + status;
        String type = "ZIINA." + status.toUpperCase();
        return switch (status) {
            case "completed" -> Optional.of(new RailEvent(eventId, type, EventKind.PAYIN_COMPLETED, id, id, money(intent)));
            case "failed", "canceled" -> Optional.of(new RailEvent(eventId, type, EventKind.PAYIN_FAILED, id, id, null));
            default -> Optional.empty();
        };
    }

    static String hmac(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    // ------------------------------------------------------------------ amounts

    /** Ziina takes amounts in minor units: 10.50 AED is 1050 fils. */
    static long minorUnits(Money m) {
        int digits = Currency.getInstance(m.currency()).getDefaultFractionDigits();
        try {
            return m.amount().setScale(digits, RoundingMode.UNNECESSARY).movePointRight(digits).longValueExact();
        } catch (ArithmeticException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AMOUNT",
                    "Use at most " + digits + " decimal places for " + m.currency());
        }
    }

    private static Money money(JsonNode intent) {
        String currency = intent.path("currency_code").asText(null);
        JsonNode amount = intent.path("amount");
        if (currency == null || !amount.isNumber()) {
            return null;
        }
        int digits = Currency.getInstance(currency).getDefaultFractionDigits();
        return new Money(amount.decimalValue().movePointLeft(digits).setScale(digits, RoundingMode.UNNECESSARY), currency);
    }

    private static String failureReason(JsonNode intent) {
        String message = intent.path("latest_error").path("message").asText(null);
        return isBlank(message) ? "Payment failed at Ziina" : "Payment failed at Ziina (" + message + ")";
    }

    // ------------------------------------------------------------------ helpers

    private static String withToken(String url) {
        return url + (url.contains("?") ? "&" : "?") + "token=" + ID_PLACEHOLDER;
    }

    private <T> T call(java.util.function.Supplier<T> request, String what) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            log.warn("Ziina could not {}: {} {}", what, e.getStatusCode(), e.getResponseBodyAsString());
            HttpStatusCode s = e.getStatusCode();
            if (s.value() == 401 || s.value() == 403) {
                throw unavailable("Ziina rejected the API key (" + s + ")");
            }
            if (s.is4xxClientError() && s.value() != 429) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_REJECTED", "Ziina could not " + what);
            }
            throw unavailable("Ziina " + what + " failed with " + s);
        } catch (RestClientException e) {
            throw unavailable("Ziina " + what + " failed: " + e.getMessage());
        }
    }

    private JsonNode parse(String body) {
        try {
            return mapper.readTree(body);
        } catch (JsonProcessingException e) {
            throw new WebhookRejectedException("Webhook body is not JSON");
        }
    }

    private static ApiException unavailable(String message) {
        log.warn(message);
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RAIL_UNAVAILABLE",
                "Ziina is not responding right now. Please try again shortly.");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
