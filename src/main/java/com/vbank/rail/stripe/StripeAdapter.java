package com.vbank.rail.stripe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vbank.common.ApiException;
import com.vbank.common.Currencies;
import com.vbank.config.AppProperties;
import com.vbank.rail.PaymentRailAdapter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Stripe Checkout, top-ups only: the customer pays on Stripe's hosted page and comes back to us. Stripe charges
 * straight away, so "capturing" reads the Checkout session and credits it once Stripe says it is paid.
 *
 * <p>Which currencies work depends on the Stripe account's country, so they are configured, not assumed.
 *
 * <p>Docs: docs.stripe.com/api/checkout/sessions, /webhooks and /currencies (read 2026-12-21).
 */
@Component
@ConditionalOnProperty(name = "app.rails.stripe.enabled", havingValue = "true")
public class StripeAdapter implements PaymentRailAdapter {
    private static final Logger log = LoggerFactory.getLogger(StripeAdapter.class);

    static final String SIGNATURE_HEADER = "Stripe-Signature";
    /** How old a signed webhook may be, as in Stripe's own libraries. Stops captured events being replayed. */
    static final long TOLERANCE_SECONDS = 300;
    /** Stripe's documented minimum charges, for the currencies this bank holds. */
    private static final Map<String, BigDecimal> MINIMUMS = Map.of(
            "USD", new BigDecimal("0.50"), "GBP", new BigDecimal("0.30"), "AED", new BigDecimal("2.00"),
            "ZAR", new BigDecimal("0.50"), "JPY", new BigDecimal("50"));

    private final AppProperties.Stripe config;
    private final RestClient http;
    private final ObjectMapper mapper;
    private final Clock clock;

    public StripeAdapter(AppProperties props, RestClient.Builder builder, ObjectMapper mapper, Clock clock) {
        this.config = props.rails().stripe();
        if (isBlank(config.secretKey())) {
            throw new IllegalStateException("app.rails.stripe is enabled but STRIPE_SECRET_KEY is not set");
        }
        boolean testKey = config.secretKey().startsWith("sk_test_") || config.secretKey().startsWith("rk_test_");
        if (!testKey && !config.allowLive()) {
            throw new IllegalStateException("STRIPE_SECRET_KEY is not a test key (sk_test_...). "
                    + "Set STRIPE_ALLOW_LIVE=true only if real cards should be charged");
        }
        this.http = builder.baseUrl(config.baseUrl()).build();
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public String code() {
        return "STRIPE";
    }

    @Override
    public String displayName() {
        return "Stripe";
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
        return config.currencies() == null ? Set.of() : config.currencies();
    }

    @Override
    public Optional<BigDecimal> minimumPayIn(String currency) {
        return Optional.ofNullable(MINIMUMS.get(currency));
    }

    // ------------------------------------------------------------------ pay-in

    @Override
    public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("mode", "payment");
        form.add("client_reference_id", requestId);
        // Our own id, not Stripe's session placeholder: it is documented for success_url but not for cancel_url.
        form.add("success_url", withToken(returnUrl, requestId));
        form.add("cancel_url", withToken(cancelUrl, requestId));
        form.add("line_items[0][quantity]", "1");
        form.add("line_items[0][price_data][currency]", amount.currency().toLowerCase(Locale.ROOT));
        form.add("line_items[0][price_data][unit_amount]", Long.toString(minorUnits(amount)));
        form.add("line_items[0][price_data][product_data][name]", "Top up your Virtual Bank account");
        // The customer agreed to an amount in the account's currency; do not let the page offer another one.
        form.add("adaptive_pricing[enabled]", "false");

        JsonNode session = call(() -> http.post().uri("/v1/checkout/sessions")
                .header("Authorization", "Bearer " + config.secretKey())
                .header("Idempotency-Key", requestId)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(JsonNode.class), "start the payment");

        String id = text(session, "id");
        String url = text(session, "url");
        if (isBlank(id) || isBlank(url)) {
            throw unavailable("Stripe did not return a payment page (request " + requestId + ")");
        }
        log.info("Stripe Checkout session {} created for {}", id, requestId);
        return new PayInSession(id, url);
    }

    @Override
    public CaptureResult capturePayIn(String sessionId, Money expected) {
        JsonNode session = call(() -> http.get().uri("/v1/checkout/sessions/{id}", sessionId)
                .header("Authorization", "Bearer " + config.secretKey())
                .retrieve()
                .body(JsonNode.class), "read the payment");
        return toCaptureResult(session);
    }

    CaptureResult toCaptureResult(JsonNode session) {
        String captureId = captureId(session);
        if (isPaid(session)) {
            return new CaptureResult(CaptureStatus.COMPLETED, captureId, money(session), null);
        }
        if ("expired".equals(text(session, "status"))) {
            return new CaptureResult(CaptureStatus.FAILED, captureId, null, "The Stripe payment page expired");
        }
        // open: not paid yet. complete but unpaid: a slower method such as a bank debit is still settling.
        return new CaptureResult(CaptureStatus.PENDING, captureId, null, null);
    }

    // ------------------------------------------------------------------ webhooks

    @Override
    public Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody) {
        if (isBlank(config.webhookSecret())) {
            throw new WebhookRejectedException("STRIPE_WEBHOOK_SECRET is not configured");
        }
        verifySignature(headers, rawBody);

        JsonNode event = parse(rawBody);
        String type = event.path("type").asText("");
        JsonNode session = event.path("data").path("object");
        String sessionId = text(session, "id");
        String eventId = text(event, "id");
        if (isBlank(sessionId) || isBlank(eventId)) {
            return Optional.empty();
        }
        EventKind kind = switch (type) {
            // "completed" only means the customer finished the page; the money may still be on its way.
            case "checkout.session.completed", "checkout.session.async_payment_succeeded" ->
                    isPaid(session) ? EventKind.PAYIN_COMPLETED : null;
            case "checkout.session.async_payment_failed", "checkout.session.expired" -> EventKind.PAYIN_FAILED;
            default -> null;
        };
        if (kind == null) {
            return Optional.empty();
        }
        return Optional.of(new RailEvent(eventId, type, kind, sessionId, captureId(session),
                kind == EventKind.PAYIN_COMPLETED ? money(session) : null));
    }

    /** Header: t=timestamp,v1=signature[,v1=...]. The signature is a hex HMAC-SHA256 of "timestamp.body". */
    private void verifySignature(Map<String, String> headers, String rawBody) {
        String header = headers.entrySet().stream()
                .filter(h -> SIGNATURE_HEADER.equalsIgnoreCase(h.getKey()))
                .map(Map.Entry::getValue).findFirst()
                .orElseThrow(() -> new WebhookRejectedException("Missing header " + SIGNATURE_HEADER));
        String timestamp = null;
        for (String part : header.split(",")) {
            if (part.trim().startsWith("t=")) {
                timestamp = part.trim().substring(2);
            }
        }
        if (timestamp == null || !timestamp.matches("\\d{1,12}")) {
            throw new WebhookRejectedException("Stripe signature has no timestamp");
        }
        byte[] expected = hmac(config.webhookSecret(), timestamp + "." + rawBody).getBytes(StandardCharsets.US_ASCII);
        boolean matches = false;
        for (String part : header.split(",")) {
            if (part.trim().startsWith("v1=")) {
                matches |= MessageDigest.isEqual(expected, part.trim().substring(3).getBytes(StandardCharsets.US_ASCII));
            }
        }
        if (!matches) {
            throw new WebhookRejectedException("Stripe signature does not match");
        }
        if (Math.abs(clock.instant().getEpochSecond() - Long.parseLong(timestamp)) > TOLERANCE_SECONDS) {
            throw new WebhookRejectedException("Stripe event is too old");
        }
    }

    static String hmac(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    // ------------------------------------------------------------------ amounts

    /** Stripe takes the smallest unit: 10.50 GBP is 1050, and 500 JPY is 500. */
    static long minorUnits(Money m) {
        Currencies.requirePrecision(m.amount(), m.currency());
        int digits = Currencies.decimals(m.currency());
        return m.amount().setScale(digits, RoundingMode.UNNECESSARY).movePointRight(digits).longValueExact();
    }

    private static Money money(JsonNode session) {
        String currency = text(session, "currency");
        JsonNode total = session.path("amount_total");
        if (currency == null || !total.isIntegralNumber()) {
            return null;
        }
        String code = currency.toUpperCase(Locale.ROOT);
        return new Money(BigDecimal.valueOf(total.longValue(), Currencies.decimals(code)), code);
    }

    private static boolean isPaid(JsonNode session) {
        return "complete".equals(text(session, "status")) && "paid".equals(text(session, "payment_status"));
    }

    /** The payment behind the session (pi_...); null until Stripe has made one. */
    private static String captureId(JsonNode session) {
        String payment = text(session, "payment_intent");
        return isBlank(payment) ? null : payment;
    }

    // ------------------------------------------------------------------ helpers

    private static String withToken(String url, String token) {
        return url + (url.contains("?") ? "&" : "?") + "token=" + token;
    }

    private <T> T call(Supplier<T> request, String what) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            JsonNode error = errorOf(e);
            log.warn("Stripe could not {}: {} {} {}", what, e.getStatusCode(), error.path("code").asText(""),
                    error.path("message").asText(""));
            HttpStatusCode s = e.getStatusCode();
            if (s.value() == 401 || s.value() == 403) {
                throw unavailable("Stripe rejected the API key (" + s + ")");
            }
            // 409: the same Idempotency-Key is in use by a parallel request. 429: too many requests.
            if (s.is4xxClientError() && s.value() != 409 && s.value() != 429) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_REJECTED", "Stripe could not " + what);
            }
            throw unavailable("Stripe " + what + " failed with " + s);
        } catch (RestClientException e) {
            throw unavailable("Stripe " + what + " failed: " + e.getMessage());
        }
    }

    private JsonNode errorOf(RestClientResponseException e) {
        try {
            return mapper.readTree(e.getResponseBodyAsString()).path("error");
        } catch (JsonProcessingException notJson) {
            return mapper.createObjectNode();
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
                "Stripe is not responding right now. Please try again shortly.");
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).isTextual() ? node.path(field).textValue() : null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
