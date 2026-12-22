package com.vbank.rail.stripe;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.rail.PaymentRailAdapter.CaptureResult;
import com.vbank.rail.PaymentRailAdapter.CaptureStatus;
import com.vbank.rail.PaymentRailAdapter.EventKind;
import com.vbank.rail.PaymentRailAdapter.Money;
import com.vbank.rail.PaymentRailAdapter.PayInSession;
import com.vbank.rail.PaymentRailAdapter.RailEvent;
import com.vbank.rail.PaymentRailAdapter.WebhookRejectedException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class StripeAdapterTest {
    private static final String BASE = "https://api.stripe.com";
    private static final String KEY = "sk_test_unit";
    private static final String SECRET = "whsec_unit";
    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
    private static final Money GBP = new Money(new BigDecimal("10.50"), "GBP");
    private static final Money YEN = new Money(new BigDecimal("1500.00"), "JPY");

    private MockRestServiceServer server;
    private StripeAdapter stripe;

    @BeforeEach
    void setUp() {
        stripe = adapter(KEY, false);
    }

    private StripeAdapter adapter(String key, boolean allowLive) {
        AppProperties props = new AppProperties(null, null, null, null, null, null, null, null,
                new AppProperties.Rails(null, null, null, null, new AppProperties.Stripe(true, BASE, key, SECRET, allowLive,
                        Set.of("GBP", "JPY", "ZAR"))), null, null, null);
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        return new StripeAdapter(props, builder, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void refusesALiveKeyUnlessItIsAllowed() {
        assertThrows(IllegalStateException.class, () -> adapter("sk_live_x", false));
        assertThrows(IllegalStateException.class, () -> adapter("", false));
        assertDoesNotThrow(() -> adapter("sk_live_x", true));
    }

    @Test
    void startsACheckoutSessionInPence() {
        server.expect(requestTo(BASE + "/v1/checkout/sessions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer " + KEY))
                .andExpect(header("Idempotency-Key", "rt-1"))
                .andExpect(content().formDataContains(Map.of(
                        "mode", "payment",
                        "client_reference_id", "rt-1",
                        "success_url", "https://bank/return/STRIPE/web?token=rt-1",
                        "cancel_url", "https://bank/cancel/STRIPE/web?token=rt-1",
                        "line_items[0][quantity]", "1",
                        "line_items[0][price_data][currency]", "gbp",
                        "line_items[0][price_data][unit_amount]", "1050")))
                .andRespond(withSuccess("""
                        {"id":"cs_test_1","status":"open","payment_status":"unpaid","url":"https://checkout.stripe.com/c/pay/cs_test_1"}
                        """, MediaType.APPLICATION_JSON));

        PayInSession s = stripe.startPayIn("rt-1", GBP, "https://bank/return/STRIPE/web", "https://bank/cancel/STRIPE/web");

        assertEquals("cs_test_1", s.providerReference());
        assertEquals("https://checkout.stripe.com/c/pay/cs_test_1", s.approvalUrl());
        server.verify();
    }

    @Test
    void yenIsSentWholeNotTimesAHundred() {
        assertEquals(1500, StripeAdapter.minorUnits(YEN));
        assertEquals(1050, StripeAdapter.minorUnits(GBP));
        assertThrows(ApiException.class, () -> StripeAdapter.minorUnits(new Money(new BigDecimal("10.5"), "JPY")));
        assertEquals(Optional.of(new BigDecimal("50")), stripe.minimumPayIn("JPY"));
    }

    @Test
    void aPaidSessionIsCapturedForItsAmount() {
        server.expect(requestTo(BASE + "/v1/checkout/sessions/cs_test_1"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"id":"cs_test_1","status":"complete","payment_status":"paid","amount_total":1500,"currency":"jpy","payment_intent":"pi_1"}
                        """, MediaType.APPLICATION_JSON));

        CaptureResult r = stripe.capturePayIn("cs_test_1", YEN);

        assertEquals(CaptureStatus.COMPLETED, r.status());
        assertEquals("pi_1", r.captureId());
        assertEquals("JPY", r.captured().currency());
        assertEquals(0, r.captured().amount().compareTo(YEN.amount()));
    }

    @Test
    void unpaidSessionsAreNeverCredited() throws Exception {
        ObjectMapper m = new ObjectMapper();
        assertEquals(CaptureStatus.PENDING, stripe.toCaptureResult(m.readTree(
                "{\"id\":\"a\",\"status\":\"open\",\"payment_status\":\"unpaid\"}")).status());
        assertEquals(CaptureStatus.PENDING, stripe.toCaptureResult(m.readTree(
                "{\"id\":\"a\",\"status\":\"complete\",\"payment_status\":\"unpaid\"}")).status());
        assertEquals(CaptureStatus.FAILED, stripe.toCaptureResult(m.readTree(
                "{\"id\":\"a\",\"status\":\"expired\",\"payment_status\":\"unpaid\"}")).status());
    }

    @Test
    void providerErrorsBecomeClearOnes() {
        server.expect(requestTo(BASE + "/v1/checkout/sessions")).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .body("{\"error\":{\"code\":\"parameter_invalid\",\"message\":\"Invalid currency\"}}").contentType(MediaType.APPLICATION_JSON));
        assertEquals("RAIL_REJECTED", assertThrows(ApiException.class,
                () -> stripe.startPayIn("rt-1", GBP, "https://bank/r", "https://bank/c")).getCode());

        stripe = adapter(KEY, false);
        server.expect(requestTo(BASE + "/v1/checkout/sessions")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        assertEquals("RAIL_UNAVAILABLE", assertThrows(ApiException.class,
                () -> stripe.startPayIn("rt-1", GBP, "https://bank/r", "https://bank/c")).getCode());
    }

    // ------------------------------------------------------------------ webhooks

    private static String event(String type, String paymentStatus) {
        return """
                {"id":"evt_1","type":"%s","data":{"object":{"id":"cs_test_1","status":"complete","payment_status":"%s","amount_total":1050,"currency":"gbp","payment_intent":"pi_1"}}}"""
                .formatted(type, paymentStatus);
    }

    private static Map<String, String> signed(String secret, String body, Instant at) {
        long t = at.getEpochSecond();
        return Map.of("stripe-signature", "t=" + t + ",v1=" + "0".repeat(64) + ",v1="
                + StripeAdapter.hmac(secret, t + "." + body) + ",v0=ignored");
    }

    @Test
    void aSignedPaidEventCompletesThePayIn() {
        String body = event("checkout.session.completed", "paid");
        RailEvent e = stripe.verifyWebhook(signed(SECRET, body, NOW), body).orElseThrow();
        assertEquals(EventKind.PAYIN_COMPLETED, e.kind());
        assertEquals("evt_1", e.eventId());
        assertEquals("cs_test_1", e.providerReference());
        assertEquals("pi_1", e.captureId());
        assertEquals(GBP, e.amount());
    }

    @Test
    void aCompletedPageWithoutMoneyIsNotCredited() {
        String body = event("checkout.session.completed", "unpaid");
        assertTrue(stripe.verifyWebhook(signed(SECRET, body, NOW), body).isEmpty());
        String later = event("checkout.session.async_payment_succeeded", "paid");
        assertEquals(EventKind.PAYIN_COMPLETED, stripe.verifyWebhook(signed(SECRET, later, NOW), later).orElseThrow().kind());
        String failed = event("checkout.session.async_payment_failed", "unpaid");
        assertEquals(EventKind.PAYIN_FAILED, stripe.verifyWebhook(signed(SECRET, failed, NOW), failed).orElseThrow().kind());
        String other = event("charge.refunded", "paid");
        assertTrue(stripe.verifyWebhook(signed(SECRET, other, NOW), other).isEmpty());
    }

    @Test
    void forgedTamperedOrOldEventsAreRejected() {
        String body = event("checkout.session.completed", "paid");
        assertThrows(WebhookRejectedException.class, () -> stripe.verifyWebhook(Map.of(), body));
        assertThrows(WebhookRejectedException.class, () -> stripe.verifyWebhook(signed("other", body, NOW), body));
        assertThrows(WebhookRejectedException.class,
                () -> stripe.verifyWebhook(signed(SECRET, body, NOW), body.replace("1050", "105000")));
        assertThrows(WebhookRejectedException.class,
                () -> stripe.verifyWebhook(signed(SECRET, body, NOW.minusSeconds(301)), body));
    }
}
