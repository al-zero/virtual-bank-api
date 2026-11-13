package com.vbank.rail.paypal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.rail.PaymentRailAdapter;
import com.vbank.rail.RailReporting;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
 * PayPal through the REST API: Orders v2 for pay-ins, Payouts v1 for withdrawals to a PayPal email, webhook
 * signature verification and the reporting API. Sandbox by default (api-m.sandbox.paypal.com).
 *
 * <p>Docs: developer.paypal.com/docs/api/orders/v2 and /docs/api/webhooks/v1/#verify-webhook-signature.
 */
@Component
@ConditionalOnProperty(name = "app.rails.paypal.enabled", havingValue = "true")
public class PayPalAdapter implements PaymentRailAdapter, RailReporting {
    private static final Logger log = LoggerFactory.getLogger(PayPalAdapter.class);

    /** Webhook headers PayPal signs with, lower-cased. */
    static final List<String> SIGNATURE_HEADERS = List.of("paypal-auth-algo", "paypal-cert-url",
            "paypal-transmission-id", "paypal-transmission-sig", "paypal-transmission-time");

    private final AppProperties.PayPal config;
    private final RestClient http;
    private final ObjectMapper mapper;
    private final Clock clock;

    private String accessToken;
    private Instant accessTokenExpiresAt = Instant.EPOCH;

    public PayPalAdapter(AppProperties props, RestClient.Builder builder, ObjectMapper mapper, Clock clock) {
        this.config = props.rails().paypal();
        if (isBlank(config.clientId()) || isBlank(config.clientSecret())) {
            throw new IllegalStateException("app.rails.paypal is enabled but PAYPAL_CLIENT_ID / PAYPAL_CLIENT_SECRET are not set");
        }
        this.http = builder.baseUrl(config.baseUrl()).build();
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public String code() {
        return "PAYPAL";
    }

    @Override
    public String displayName() {
        return "PayPal";
    }

    @Override
    public boolean canPayIn() {
        return true;
    }

    @Override
    public boolean canPayOut() {
        return true;
    }

    @Override
    public PayoutDestination payoutDestination() {
        return PayoutDestination.EMAIL;
    }

    @Override
    public Set<String> currencies() {
        return config.currencies();
    }

    // ------------------------------------------------------------------ pay-in

    @Override
    public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl) {
        Map<String, Object> experience = new LinkedHashMap<>();
        experience.put("brand_name", config.brandName());
        experience.put("user_action", "PAY_NOW");
        experience.put("shipping_preference", "NO_SHIPPING");
        experience.put("return_url", returnUrl);
        experience.put("cancel_url", cancelUrl);
        Map<String, Object> body = Map.of(
                "intent", "CAPTURE",
                "purchase_units", List.of(Map.of(
                        "reference_id", requestId,
                        "custom_id", requestId,
                        "description", "Top up your Virtual Bank account",
                        "amount", Map.of("currency_code", amount.currency(), "value", value(amount)))),
                "payment_source", Map.of("paypal", Map.of("experience_context", experience)));

        JsonNode order = call(() -> http.post().uri("/v2/checkout/orders")
                .header("Authorization", "Bearer " + token())
                .header("PayPal-Request-Id", requestId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class), "create order");

        String approval = null;
        for (JsonNode link : order.path("links")) {
            String rel = link.path("rel").asText();
            // "payer-action" with payment_source; "approve" in the older flow.
            if ("payer-action".equals(rel) || "approve".equals(rel)) {
                approval = link.path("href").asText();
            }
        }
        if (approval == null) {
            throw unavailable("PayPal did not return an approval link (order " + order.path("id").asText() + ")");
        }
        return new PayInSession(order.path("id").asText(), approval);
    }

    @Override
    public CaptureResult capturePayIn(String orderId, Money expected) {
        JsonNode order;
        try {
            order = http.post().uri("/v2/checkout/orders/{id}/capture", orderId)
                    .header("Authorization", "Bearer " + token())
                    // Same request id on every retry: PayPal returns the first capture instead of a second one.
                    .header("PayPal-Request-Id", "capture-" + orderId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{}")
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            String issue = issue(e);
            if ("ORDER_ALREADY_CAPTURED".equals(issue)) {
                order = getOrder(orderId);
            } else if ("ORDER_NOT_APPROVED".equals(issue) || "PAYER_ACTION_REQUIRED".equals(issue)) {
                return new CaptureResult(CaptureStatus.PENDING, null, null, null);
            } else if (e.getStatusCode().is4xxClientError()) {
                log.warn("PayPal refused capture of {}: {} {}", orderId, e.getStatusCode(), issue);
                return new CaptureResult(CaptureStatus.FAILED, null, null, issue == null ? "Refused by PayPal" : issue);
            } else {
                throw unavailable("PayPal capture failed with " + e.getStatusCode());
            }
        } catch (RestClientException e) {
            throw unavailable("PayPal capture failed: " + e.getMessage());
        }
        return toCaptureResult(order);
    }

    private JsonNode getOrder(String orderId) {
        return call(() -> http.get().uri("/v2/checkout/orders/{id}", orderId)
                .header("Authorization", "Bearer " + token())
                .retrieve()
                .body(JsonNode.class), "get order");
    }

    private CaptureResult toCaptureResult(JsonNode order) {
        JsonNode capture = order.path("purchase_units").path(0).path("payments").path("captures").path(0);
        if (capture.isMissingNode()) {
            return new CaptureResult(CaptureStatus.PENDING, null, null, null);
        }
        Money captured = money(capture.path("amount"));
        String captureId = capture.path("id").asText();
        return switch (capture.path("status").asText()) {
            case "COMPLETED" -> new CaptureResult(CaptureStatus.COMPLETED, captureId, captured, null);
            // PENDING: PayPal holds it (e.g. review); a PAYMENT.CAPTURE.COMPLETED webhook follows.
            case "PENDING" -> new CaptureResult(CaptureStatus.PENDING, captureId, captured, null);
            default -> new CaptureResult(CaptureStatus.FAILED, captureId, captured,
                    "Capture " + capture.path("status").asText().toLowerCase());
        };
    }

    // ------------------------------------------------------------------ payouts

    @Override
    public PayoutResult payOut(String requestId, Money amount, String email, String note) {
        Map<String, Object> body = Map.of(
                "sender_batch_header", Map.of(
                        "sender_batch_id", requestId,
                        "email_subject", "You received money from " + config.brandName(),
                        "email_message", note),
                "items", List.of(Map.of(
                        "recipient_type", "EMAIL",
                        "receiver", email,
                        "note", note,
                        "sender_item_id", requestId,
                        "amount", Map.of("value", value(amount), "currency", amount.currency()))));
        JsonNode res;
        try {
            res = http.post().uri("/v1/payments/payouts")
                    .header("Authorization", "Bearer " + token())
                    // PayPal returns the first response for a repeated id, so a retry never pays twice.
                    .header("PayPal-Request-Id", "payout-" + requestId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is4xxClientError() && e.getStatusCode().value() != 401 && e.getStatusCode().value() != 429) {
                // PayPal refused it outright: nothing was sent, so the customer can have the money back.
                String reason = payoutRefusal(e);
                log.warn("PayPal refused payout {}: {} {}", requestId, e.getStatusCode(), reason);
                return new PayoutResult(PayoutStatus.FAILED, null, null, reason);
            }
            // Unknown outcome: keep the money held; the same request id finds out later.
            throw unavailable("PayPal payout failed with " + e.getStatusCode());
        } catch (RestClientException e) {
            throw unavailable("PayPal payout failed: " + e.getMessage());
        }
        JsonNode header = res.path("batch_header");
        return new PayoutResult(PayoutStatus.PENDING, header.path("payout_batch_id").asText(),
                header.path("batch_status").asText(null), null);
    }

    @Override
    public PayoutResult payoutStatus(String batchId) {
        JsonNode res = call(() -> http.get().uri("/v1/payments/payouts/{id}", batchId)
                .header("Authorization", "Bearer " + token())
                .retrieve()
                .body(JsonNode.class), "read payout");
        JsonNode item = res.path("items").path(0);
        String batchStatus = res.path("batch_header").path("batch_status").asText("");
        if (item.isMissingNode()) {
            return switch (batchStatus) {
                case "DENIED", "CANCELED" -> new PayoutResult(PayoutStatus.FAILED, batchId, batchStatus,
                        "PayPal " + batchStatus.toLowerCase() + " the payout");
                default -> new PayoutResult(PayoutStatus.PENDING, batchId, batchStatus, null);
            };
        }
        String status = item.path("transaction_status").asText("");
        String error = item.path("errors").path("name").asText(null);
        return switch (status) {
            case "SUCCESS" -> new PayoutResult(PayoutStatus.COMPLETED, batchId, status, null);
            case "FAILED", "RETURNED", "BLOCKED", "REFUNDED", "REVERSED", "DENIED" -> new PayoutResult(PayoutStatus.FAILED,
                    batchId, status, payoutReason(status, error));
            // UNCLAIMED: sent to an email with no PayPal account yet; PayPal returns it after 30 days if unclaimed.
            default -> new PayoutResult(PayoutStatus.PENDING, batchId, status.isEmpty() ? batchStatus : status, null);
        };
    }

    private String payoutRefusal(RestClientResponseException e) {
        String issue = issue(e);
        if (issue == null) return "Refused by PayPal";
        return switch (issue) {
            case "INSUFFICIENT_FUNDS" -> "PayPal payouts are paused (not enough funds in the bank's PayPal account)";
            case "RECEIVER_UNREGISTERED", "RECEIVER_UNCONFIRMED" -> "That PayPal account cannot receive money";
            case "AUTHORIZATION_ERROR", "NOT_AUTHORIZED" -> "PayPal payouts are not enabled for the bank yet";
            default -> "Refused by PayPal (" + issue + ")";
        };
    }

    private static String payoutReason(String status, String error) {
        String base = switch (status) {
            case "RETURNED" -> "Not claimed in time, returned by PayPal";
            case "BLOCKED" -> "Blocked by PayPal";
            case "REFUNDED", "REVERSED" -> "Reversed by PayPal";
            case "DENIED" -> "Denied by PayPal";
            default -> "PayPal could not pay it";
        };
        return error == null ? base : base + " (" + error + ")";
    }

    // ------------------------------------------------------------------ webhooks

    @Override
    public Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody) {
        if (isBlank(config.webhookId())) {
            throw new WebhookRejectedException("PAYPAL_WEBHOOK_ID is not configured");
        }
        Map<String, String> h = new LinkedHashMap<>();
        headers.forEach((k, v) -> h.put(k.toLowerCase(), v));
        for (String name : SIGNATURE_HEADERS) {
            if (isBlank(h.get(name))) {
                throw new WebhookRejectedException("Missing header " + name);
            }
        }
        // The event goes back to PayPal byte for byte: re-serialising it could change what was signed.
        String request = "{\"auth_algo\":" + json(h.get("paypal-auth-algo"))
                + ",\"cert_url\":" + json(h.get("paypal-cert-url"))
                + ",\"transmission_id\":" + json(h.get("paypal-transmission-id"))
                + ",\"transmission_sig\":" + json(h.get("paypal-transmission-sig"))
                + ",\"transmission_time\":" + json(h.get("paypal-transmission-time"))
                + ",\"webhook_id\":" + json(config.webhookId())
                + ",\"webhook_event\":" + rawBody + "}";
        JsonNode result = call(() -> http.post().uri("/v1/notifications/verify-webhook-signature")
                .header("Authorization", "Bearer " + token())
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(JsonNode.class), "verify webhook");
        if (!"SUCCESS".equals(result.path("verification_status").asText())) {
            throw new WebhookRejectedException("PayPal signature verification failed");
        }

        JsonNode event = parse(rawBody);
        String type = event.path("event_type").asText();
        String eventId = event.path("id").asText();
        JsonNode resource = event.path("resource");
        return switch (type) {
            case "CHECKOUT.ORDER.APPROVED" -> Optional.of(new RailEvent(eventId, type, EventKind.PAYIN_APPROVED,
                    resource.path("id").asText(), null, null));
            case "PAYMENT.CAPTURE.COMPLETED" -> Optional.of(new RailEvent(eventId, type, EventKind.PAYIN_COMPLETED,
                    orderIdOf(resource), resource.path("id").asText(), money(resource.path("amount"))));
            case "PAYMENT.CAPTURE.DENIED", "PAYMENT.CAPTURE.DECLINED" -> Optional.of(new RailEvent(eventId, type,
                    EventKind.PAYIN_FAILED, orderIdOf(resource), resource.path("id").asText(), money(resource.path("amount"))));
            default -> payoutEvent(eventId, type, resource);
        };
    }

    /** PAYMENT.PAYOUTS-ITEM.* and PAYMENT.PAYOUTSBATCH.*: the handler re-reads the payout, so only the batch id matters. */
    private static Optional<RailEvent> payoutEvent(String eventId, String type, JsonNode resource) {
        if (type.startsWith("PAYMENT.PAYOUTS-ITEM.")) {
            return Optional.of(new RailEvent(eventId, type, EventKind.PAYOUT_UPDATED,
                    resource.path("payout_batch_id").asText(null), null, null));
        }
        if (type.startsWith("PAYMENT.PAYOUTSBATCH.")) {
            return Optional.of(new RailEvent(eventId, type, EventKind.PAYOUT_UPDATED,
                    resource.path("batch_header").path("payout_batch_id").asText(null), null, null));
        }
        return Optional.empty();
    }

    private static String orderIdOf(JsonNode capture) {
        return capture.path("supplementary_data").path("related_ids").path("order_id").asText(null);
    }

    // ------------------------------------------------------------------ reporting (operators)

    /** PayPal's date format for the reporting API, in UTC. */
    private static final java.time.format.DateTimeFormatter REPORT_TIME =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ").withZone(java.time.ZoneOffset.UTC);

    @Override
    public List<ProviderBalance> balances() {
        JsonNode res = reporting(() -> http.get().uri("/v1/reporting/balances?currency_code=ALL")
                .header("Authorization", "Bearer " + token())
                .retrieve()
                .body(JsonNode.class), "balances");
        List<ProviderBalance> out = new java.util.ArrayList<>();
        Instant asOf = parseTime(res.path("as_of_time").asText(null));
        for (JsonNode b : res.path("balances")) {
            out.add(new ProviderBalance(b.path("currency").asText(), b.path("primary").asBoolean(),
                    decimal(b.path("total_balance")), decimal(b.path("available_balance")),
                    decimal(b.path("withheld_balance")), asOf));
        }
        return out;
    }

    /** PayPal allows at most 31 days per request; callers keep within that. */
    @Override
    public List<ProviderTransaction> transactions(Instant from, Instant to) {
        String query = "/v1/reporting/transactions?start_date=" + encode(REPORT_TIME.format(from))
                + "&end_date=" + encode(REPORT_TIME.format(to))
                + "&fields=transaction_info,payer_info&page_size=100&page=1";
        JsonNode res = reporting(() -> http.get().uri(java.net.URI.create(config.baseUrl() + query))
                .header("Authorization", "Bearer " + token())
                .retrieve()
                .body(JsonNode.class), "transactions");
        List<ProviderTransaction> out = new java.util.ArrayList<>();
        for (JsonNode d : res.path("transaction_details")) {
            JsonNode t = d.path("transaction_info");
            JsonNode payer = d.path("payer_info");
            JsonNode name = payer.path("payer_name");
            String full = name.path("alternate_full_name").asText(
                    (name.path("given_name").asText("") + " " + name.path("surname").asText("")).trim());
            JsonNode amount = t.path("transaction_amount");
            out.add(new ProviderTransaction(
                    t.path("transaction_id").asText(),
                    eventLabel(t.path("transaction_event_code").asText(), decimal(amount)),
                    statusLabel(t.path("transaction_status").asText()),
                    decimal(amount),
                    amount.path("currency_code").asText(),
                    t.path("fee_amount").isMissingNode() ? null : decimal(t.path("fee_amount")),
                    full.isEmpty() ? null : full,
                    payer.path("email_address").asText(null),
                    t.path("custom_field").asText(null),
                    parseTime(t.path("transaction_initiation_date").asText(null))));
        }
        out.sort((a, b) -> b.at() == null || a.at() == null ? 0 : b.at().compareTo(a.at()));
        return out;
    }

    /** Reporting has its own permission at PayPal ("Transaction search"), so say how to fix it when it is off. */
    private JsonNode reporting(java.util.function.Supplier<JsonNode> request, String what) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 403) {
                // A token keeps the permissions it was issued with: forget it, so the next try picks up
                // "Transaction search" once it is switched on.
                synchronized (this) {
                    accessToken = null;
                }
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_REPORTING_OFF",
                        "PayPal refused the " + what + " report. In the PayPal developer dashboard, open the app, tick "
                                + "\"Transaction search\" under Features, save, and try again (it can take a few minutes).");
            }
            log.warn("PayPal {} report failed: {} {}", what, e.getStatusCode(), e.getResponseBodyAsString());
            throw unavailable("PayPal " + what + " report failed with " + e.getStatusCode());
        } catch (RestClientException e) {
            throw unavailable("PayPal " + what + " report failed: " + e.getMessage());
        }
    }

    /** PayPal transaction event codes, grouped (developer.paypal.com/docs/transaction-search/transaction-event-codes). */
    static String eventLabel(String code, BigDecimal amount) {
        if (code == null || code.length() < 3) return "Other";
        return switch (code.substring(0, 3)) {
            case "T00" -> amount != null && amount.signum() < 0 ? "Payment sent" : "Payment received";
            case "T01" -> "Fee";
            case "T03" -> "Bank deposit";
            case "T04" -> "Withdrawal to bank";
            case "T05", "T06" -> "Card payment";
            case "T11" -> "Refund";
            case "T12" -> "Adjustment";
            case "T15", "T16" -> "Hold or release";
            case "T19", "T20" -> "Reversal";
            default -> "Other (" + code + ")";
        };
    }

    static String statusLabel(String s) {
        return switch (s == null ? "" : s) {
            case "S" -> "Completed";
            case "P" -> "Pending";
            case "D" -> "Denied";
            case "V" -> "Reversed";
            case "F" -> "Partly refunded";
            default -> s;
        };
    }

    private static BigDecimal decimal(JsonNode money) {
        String v = money.path("value").asText(null);
        return v == null ? null : new BigDecimal(v);
    }

    private static Instant parseTime(String s) {
        if (s == null) return null;
        try {
            return java.time.OffsetDateTime.parse(s, java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ"))
                    .toInstant();
        } catch (java.time.format.DateTimeParseException e) {
            try {
                return java.time.OffsetDateTime.parse(s).toInstant();
            } catch (java.time.format.DateTimeParseException e2) {
                return null;
            }
        }
    }

    private static String encode(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ plumbing

    /** OAuth client-credentials token, reused until a minute before it expires. */
    synchronized String token() {
        Instant now = clock.instant();
        if (accessToken != null && now.isBefore(accessTokenExpiresAt)) {
            return accessToken;
        }
        String basic = Base64.getEncoder().encodeToString(
                (config.clientId() + ":" + config.clientSecret()).getBytes(StandardCharsets.UTF_8));
        JsonNode res;
        try {
            res = http.post().uri("/v1/oauth2/token")
                    .header("Authorization", "Basic " + basic)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body("grant_type=client_credentials")
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 401) {
                throw unavailable("PayPal rejected the client id or secret");
            }
            throw unavailable("PayPal token request failed with " + e.getStatusCode());
        } catch (RestClientException e) {
            throw unavailable("PayPal token request failed: " + e.getMessage());
        }
        accessToken = res.path("access_token").asText();
        accessTokenExpiresAt = now.plusSeconds(Math.max(0, res.path("expires_in").asLong() - 60));
        return accessToken;
    }

    private <T> T call(java.util.function.Supplier<T> request, String what) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            log.warn("PayPal {} failed: {} {}", what, e.getStatusCode(), e.getResponseBodyAsString());
            HttpStatusCode s = e.getStatusCode();
            if (s.is4xxClientError() && s.value() != 401 && s.value() != 429) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_REJECTED",
                        "PayPal could not " + what + (issue(e) == null ? "" : " (" + issue(e) + ")"));
            }
            throw unavailable("PayPal " + what + " failed with " + s);
        } catch (RestClientException e) {
            throw unavailable("PayPal " + what + " failed: " + e.getMessage());
        }
    }

    /** First "issue" code from a PayPal error body, e.g. ORDER_ALREADY_CAPTURED. */
    private String issue(RestClientResponseException e) {
        try {
            JsonNode body = mapper.readTree(e.getResponseBodyAsString());
            JsonNode issue = body.path("details").path(0).path("issue");
            return issue.isMissingNode() ? body.path("name").asText(null) : issue.asText();
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    private JsonNode parse(String raw) {
        try {
            return mapper.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new WebhookRejectedException("Webhook body is not JSON");
        }
    }

    private String json(String s) {
        try {
            return mapper.writeValueAsString(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Money money(JsonNode amount) {
        if (amount.isMissingNode()) {
            return null;
        }
        return new Money(new BigDecimal(amount.path("value").asText()), amount.path("currency_code").asText());
    }

    /** PayPal wants a string with the currency's decimals; all currencies used here have 2. */
    static String value(Money m) {
        return m.amount().setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    private static ApiException unavailable(String message) {
        log.warn(message);
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RAIL_UNAVAILABLE",
                "PayPal is not responding right now. Please try again shortly.");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
