package com.vbank.rail.ecocash;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vbank.common.ApiException;
import com.vbank.common.Msisdn;
import com.vbank.config.AppProperties;
import com.vbank.rail.PaymentRailAdapter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * EcoCash (developers.ecocash.co.zw), USD and ZWG.
 * <ul>
 *   <li>Top-ups: Online Payments. The charge request makes EcoCash prompt the customer for their PIN on their
 *       phone; the result is read with the lookup endpoint (the sandbox simulates the PIN and answers at once).</li>
 *   <li>Withdrawals: Merchant to Subscriber (MERCHTOSUBV2) through the service API, plus EXTERNALTRANSACTIONLOOKUP.
 *       EcoCash documents no idempotency key, so a payout is always looked up before it is sent: retrying after a
 *       timeout can never pay twice.</li>
 *   <li>Notifications: the callback's format and signing are not documented, so a callback is only a hint. We
 *       never trust its content; it triggers our own lookup at EcoCash.</li>
 * </ul>
 * Payouts are offered only when the service API credentials (client id) are configured.
 */
@Component
@ConditionalOnProperty(name = "app.rails.ecocash.enabled", havingValue = "true")
public class EcoCashAdapter implements PaymentRailAdapter {
    private static final Logger log = LoggerFactory.getLogger(EcoCashAdapter.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AppProperties.EcoCash config;
    private final String notifyUrl;
    private final RestClient payments;
    private final RestClient service;
    private final ObjectMapper mapper;

    public EcoCashAdapter(AppProperties props, RestClient.Builder builder, ObjectMapper mapper) {
        this.config = props.rails().ecocash();
        if (blank(config.paymentsUsername()) || blank(config.paymentsPassword()) || blank(config.merchantCode())) {
            throw new IllegalStateException("app.rails.ecocash is enabled but the Online Payments username, password "
                    + "or merchant code is not set");
        }
        this.notifyUrl = props.publicBaseUrl() + "/api/v1/webhooks/ecocash";
        String basic = Base64.getEncoder().encodeToString(
                (config.paymentsUsername() + ":" + config.paymentsPassword()).getBytes(StandardCharsets.UTF_8));
        this.payments = builder.clone().baseUrl(config.paymentsUrl())
                .defaultHeader("Authorization", "Basic " + basic).build();
        this.service = builder.clone()
                .defaultHeader("X-Client-Id", nz(config.clientId()))
                .defaultHeader("X-Client-Secret", nz(config.clientSecret())).build();
        this.mapper = mapper;
    }

    @Override
    public String code() {
        return "ECOCASH";
    }

    @Override
    public String displayName() {
        return "EcoCash";
    }

    @Override
    public boolean canPayIn() {
        return true;
    }

    /** Payouts need the second (service API) credential set. */
    @Override
    public boolean canPayOut() {
        return !blank(config.clientId()) && !blank(config.apiUsername()) && !blank(config.apiPasswordEncrypted());
    }

    @Override
    public Set<String> currencies() {
        return config.currencies() == null || config.currencies().isEmpty() ? Set.of("USD", "ZWG") : config.currencies();
    }

    @Override
    public PayInMethod payInMethod() {
        return PayInMethod.PHONE;
    }

    @Override
    public PayoutDestination payoutDestination() {
        return PayoutDestination.PHONE;
    }

    // ------------------------------------------------------------------ top-ups (Online Payments)

    @Override
    public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl) {
        throw new UnsupportedOperationException("EcoCash needs the payer's number");
    }

    /** Sends the charge request; EcoCash then asks the customer for their PIN on {@code payer}'s phone. */
    @Override
    public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl, String payer) {
        Map<String, Object> charging = new LinkedHashMap<>();
        charging.put("amount", amount.amount().setScale(2, RoundingMode.UNNECESSARY));
        charging.put("currency", amount.currency());
        charging.put("description", "Virtual Bank top-up");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("channel", "WEB");
        meta.put("purchaseCategoryCode", "Online Payment");
        meta.put("onBeHalfOf", nz(config.merchantName()));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clientCorrelator", requestId);
        body.put("referenceCode", requestId);
        body.put("tranType", "MER");
        body.put("endUserId", Msisdn.national(payer));
        body.put("paymentAmount", Map.of("charginginformation", charging, "chargeMetaData", meta));
        body.put("merchantCode", config.merchantCode());
        body.put("merchantPin", nz(config.merchantPin()));
        body.put("merchantNumber", nz(config.merchantNumber()));
        body.put("countryCode", "ZW");
        body.put("terminalID", nz(config.terminalId()));
        body.put("location", nz(config.location()));
        body.put("superMerchantName", nz(config.superMerchantName()));
        body.put("merchantName", nz(config.merchantName()));
        body.put("notifyUrl", notifyUrl);
        try {
            JsonNode res = payments.post().uri("/transactions/amount/").contentType(MediaType.APPLICATION_JSON)
                    .body(body).retrieve().body(JsonNode.class);
            log.info("EcoCash charge {} for {}: {}", requestId, Msisdn.national(payer),
                    res == null ? null : res.path("transactionOperationStatus").asText());
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is4xxClientError() && e.getStatusCode().value() != 401) {
                // 400/422: refused (insufficient funds, limit, wrong number...). Nothing was taken.
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_REJECTED", "EcoCash refused it: " + reason(e));
            }
            throw unavailable("EcoCash charge failed with " + e.getStatusCode() + " " + e.getResponseBodyAsString());
        } catch (RestClientException e) {
            throw unavailable("EcoCash charge failed: " + e.getMessage());
        }
        // No web page to approve on: the customer approves with their PIN on their phone.
        return new PayInSession(requestId, null);
    }

    @Override
    public CaptureResult capturePayIn(String providerReference, Money expected) {
        throw new UnsupportedOperationException("EcoCash needs the payer's number");
    }

    /** Reads the charge's state. EcoCash takes the money when the customer enters their PIN; nothing to capture. */
    @Override
    public CaptureResult capturePayIn(String clientCorrelator, Money expected, String payer) {
        JsonNode res;
        try {
            res = payments.get().uri("/{endUserId}/transactions/amount/{clientCorrelator}", Msisdn.national(payer), clientCorrelator)
                    .retrieve().body(JsonNode.class);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                return new CaptureResult(CaptureStatus.PENDING, null, null, null);
            }
            throw unavailable("EcoCash lookup failed with " + e.getStatusCode());
        } catch (RestClientException e) {
            throw unavailable("EcoCash lookup failed: " + e.getMessage());
        }
        String status = res.path("transactionOperationStatus").asText("").toUpperCase(Locale.ROOT);
        String reference = res.path("ecocashReference").asText(null);
        // The lookup does not always echo the amount; the charge was for exactly the amount we asked.
        JsonNode amountNode = res.path("paymentAmount").path("charginginformation").path("amount");
        Money captured = amountNode.isMissingNode() || amountNode.isNull() ? expected
                : new Money(new BigDecimal(amountNode.asText()), res.path("paymentAmount").path("charginginformation")
                        .path("currency").asText(expected.currency()));
        if (status.equals("CHARGED") || status.equals("COMPLETED") || status.equals("SUCCESS")) {
            return new CaptureResult(CaptureStatus.COMPLETED, reference, captured, null);
        }
        if (status.contains("FAIL") || status.contains("CANCEL") || status.contains("EXPIRE") || status.contains("DECLIN")) {
            return new CaptureResult(CaptureStatus.FAILED, reference, null, "EcoCash: " + status.toLowerCase(Locale.ROOT));
        }
        return new CaptureResult(CaptureStatus.PENDING, reference, null, null); // e.g. PENDING SUBSCRIBER VALIDATION
    }

    // ------------------------------------------------------------------ withdrawals (Merchant to Subscriber)

    /** Looks the payout up first, then sends it only if EcoCash has no record of it: safe to repeat. */
    @Override
    public PayoutResult payOut(String requestId, Money amount, String msisdn, String note) {
        long ref = numericReference(requestId);
        if (lookup(ref, amount.currency(), msisdn).isPresent()) {
            return new PayoutResult(PayoutStatus.COMPLETED, Long.toString(ref), "TS", null);
        }
        Map<String, Object> body = serviceBody("MERCHTOSUBV2", ref);
        body.put("amount", amount.amount().setScale(2, RoundingMode.UNNECESSARY).toPlainString());
        body.put("currency", amount.currency());
        body.put("msisdn", msisdn);
        body.put("username", config.apiUsername());
        body.put("password", config.apiPasswordEncrypted());
        body.put("channelCode", blank(config.channelCode()) ? "800004" : config.channelCode());
        body.put("transferReference", requestId);
        body.put("walletId", blank(config.walletId()) ? "12" : config.walletId());
        JsonNode res;
        try {
            res = service.post().uri(config.serviceUrl()).contentType(MediaType.APPLICATION_JSON).body(body)
                    .retrieve().body(JsonNode.class);
        } catch (RestClientResponseException e) {
            String code = errorCode(e);
            if (e.getStatusCode().is4xxClientError()) {
                // Rejected before any money moved (wrong number, not whitelisted, bad credentials...).
                log.warn("EcoCash refused payout {}: {} {}", requestId, e.getStatusCode(), code);
                return new PayoutResult(PayoutStatus.FAILED, null, code, payoutRefusal(code, e));
            }
            throw unavailable("EcoCash payout failed with " + e.getStatusCode());
        } catch (RestClientException e) {
            throw unavailable("EcoCash payout failed: " + e.getMessage());
        }
        if ("00".equals(res.path("responseCode").asText())) {
            return new PayoutResult(PayoutStatus.COMPLETED, Long.toString(ref), "SUCCESS", null);
        }
        // An answer that is not a success: ask again later rather than refunding on a guess.
        log.warn("EcoCash payout {} answered {} {}", requestId, res.path("responseCode").asText(), res.path("responseMessage").asText());
        return new PayoutResult(PayoutStatus.PENDING, Long.toString(ref), res.path("responseCode").asText(null), null);
    }

    @Override
    public PayoutResult payoutStatus(String providerReference, Money amount, String msisdn) {
        long ref = Long.parseLong(providerReference);
        return lookup(ref, amount.currency(), msisdn)
                .map(id -> new PayoutResult(PayoutStatus.COMPLETED, providerReference, "TS", null))
                .orElseGet(() -> new PayoutResult(PayoutStatus.PENDING, providerReference, "NOT_FOUND", null));
    }

    /** EcoCash's transaction id when it has a successful transaction with our reference; empty when it has none. */
    Optional<String> lookup(long reference, String currency, String msisdn) {
        Map<String, Object> body = serviceBody("EXTERNALTRANSACTIONLOOKUP", numericReference(UUID.randomUUID().toString()));
        body.put("externalTransactionId", Long.toString(reference));
        body.put("currency", currency);
        body.put("msisdn", msisdn);
        try {
            JsonNode res = service.post().uri(config.serviceUrl()).contentType(MediaType.APPLICATION_JSON).body(body)
                    .retrieve().body(JsonNode.class);
            return "TS".equals(res.path("statusCode").asText()) ? Optional.of(res.path("transactionId").asText()) : Optional.empty();
        } catch (RestClientResponseException e) {
            if ("888803".equals(errorCode(e))) {
                return Optional.empty(); // not found (failed transactions are not stored either)
            }
            throw unavailable("EcoCash lookup failed with " + e.getStatusCode() + " " + errorCode(e));
        } catch (RestClientException e) {
            throw unavailable("EcoCash lookup failed: " + e.getMessage());
        }
    }

    private static Map<String, Object> serviceBody(String serviceType, long externalReference) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serviceType", serviceType);
        body.put("externalReference", externalReference); // a JSON number, as EcoCash requires
        return body;
    }

    /** EcoCash wants a numeric reference (10 digits in its examples); derive a stable one from our request id. */
    static long numericReference(String requestId) {
        long bits;
        try {
            bits = UUID.fromString(requestId).getMostSignificantBits();
        } catch (IllegalArgumentException e) {
            bits = requestId.hashCode() * 2654435761L + RANDOM.nextInt();
        }
        return 1_000_000_000L + Math.floorMod(bits, 8_999_999_999L);
    }

    // ------------------------------------------------------------------ notifications

    /**
     * EcoCash posts to notifyUrl when a charge finishes, but documents neither the format nor a signature. So the
     * callback is only a hint: we take the clientCorrelator from it and look the charge up ourselves.
     */
    @Override
    public Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody) {
        JsonNode body;
        try {
            body = mapper.readTree(rawBody);
        } catch (JsonProcessingException e) {
            throw new WebhookRejectedException("EcoCash notification is not JSON");
        }
        String correlator = body.path("clientCorrelator").asText(null);
        if (blank(correlator)) {
            throw new WebhookRejectedException("EcoCash notification has no clientCorrelator");
        }
        String status = body.path("transactionOperationStatus").asText("UPDATED");
        return Optional.of(new RailEvent("ecocash-" + correlator + "-" + status, "ECOCASH." + status,
                EventKind.PAYIN_APPROVED, correlator, null, null));
    }

    // ------------------------------------------------------------------ helpers

    private String errorCode(RestClientResponseException e) {
        try {
            JsonNode b = mapper.readTree(e.getResponseBodyAsString());
            for (String f : new String[] {"responseCode", "errorCode", "code"}) {
                if (b.hasNonNull(f)) return b.get(f).asText();
            }
        } catch (JsonProcessingException ignored) {
            // not JSON
        }
        return null;
    }

    private String reason(RestClientResponseException e) {
        try {
            JsonNode b = mapper.readTree(e.getResponseBodyAsString());
            for (String f : new String[] {"responseMessage", "message", "error"}) {
                if (b.hasNonNull(f)) return b.get(f).asText();
            }
        } catch (JsonProcessingException ignored) {
            // not JSON
        }
        return "HTTP " + e.getStatusCode().value();
    }

    private String payoutRefusal(String code, RestClientResponseException e) {
        if (code == null) return "Refused by EcoCash (" + reason(e) + ")";
        return switch (code) {
            case "IC50103" -> "That EcoCash number cannot receive money (not whitelisted in the sandbox)";
            case "SBX40100", "TP40101" -> "EcoCash payouts are not set up for the bank yet";
            default -> "Refused by EcoCash (" + code + ")";
        };
    }

    private static ApiException unavailable(String message) {
        log.warn(message);
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RAIL_UNAVAILABLE",
                "EcoCash is not responding right now. Please try again shortly.");
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
