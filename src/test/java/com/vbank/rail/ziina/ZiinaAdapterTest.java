package com.vbank.rail.ziina;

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

class ZiinaAdapterTest {
    private static final String BASE = "https://api-v2.ziina.com/api";
    private static final String SECRET = "whsec-test";
    private static final Money TEN_AED = new Money(new BigDecimal("10.50"), "AED");

    private MockRestServiceServer server;
    private ZiinaAdapter ziina;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties(null, null, null, null, null, null, null, null,
                new AppProperties.Rails(null, null, null,
                        new AppProperties.Ziina(true, BASE, "KEY", SECRET, true, Set.of("AED")), null), null, null, null);
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        ziina = new ZiinaAdapter(props, builder, new ObjectMapper());
    }

    @Test
    void isATopUpOnlyAedRailWithATwoDirhamMinimum() {
        assertEquals("ZIINA", ziina.code());
        assertTrue(ziina.canPayIn());
        assertFalse(ziina.canPayOut());
        assertEquals(Set.of("AED"), ziina.currencies());
        assertEquals(Optional.of(new BigDecimal("2.00")), ziina.minimumPayIn("AED"));
    }

    @Test
    void createsATestPaymentIntentInFilsWithTheIdInTheReturnUrls() {
        server.expect(requestTo(BASE + "/payment_intent"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer KEY"))
                .andExpect(jsonPath("$.amount").value(1050))
                .andExpect(jsonPath("$.currency_code").value("AED"))
                .andExpect(jsonPath("$.test").value(true))
                .andExpect(jsonPath("$.success_url").value("https://bank/return/ZIINA/web?token={PAYMENT_INTENT_ID}"))
                .andExpect(jsonPath("$.failure_url").value("https://bank/return/ZIINA/web?token={PAYMENT_INTENT_ID}"))
                .andExpect(jsonPath("$.cancel_url").value("https://bank/cancel/ZIINA/web?token={PAYMENT_INTENT_ID}"))
                .andRespond(withSuccess("""
                        {"id":"pi_1","status":"requires_payment_instrument","amount":1050,"currency_code":"AED",
                         "redirect_url":"https://pay.ziina.com/pi_1"}
                        """, MediaType.APPLICATION_JSON));

        PayInSession s = ziina.startPayIn("rt-1", TEN_AED, "https://bank/return/ZIINA/web", "https://bank/cancel/ZIINA/web");

        assertEquals("pi_1", s.providerReference());
        assertEquals("https://pay.ziina.com/pi_1", s.approvalUrl());
        server.verify();
    }

    @Test
    void aRefusedIntentIsReportedAsRejected() {
        server.expect(requestTo(BASE + "/payment_intent"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).body("{\"message\":\"amount too small\"}")
                        .contentType(MediaType.APPLICATION_JSON));

        ApiException e = assertThrows(ApiException.class,
                () -> ziina.startPayIn("rt-1", TEN_AED, "https://bank/r", "https://bank/c"));
        assertEquals("RAIL_REJECTED", e.getCode());
    }

    @Test
    void aCompletedIntentIsCapturedForItsAmount() {
        server.expect(requestTo(BASE + "/payment_intent/pi_1"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer KEY"))
                .andRespond(withSuccess("""
                        {"id":"pi_1","status":"completed","amount":1050,"currency_code":"AED"}
                        """, MediaType.APPLICATION_JSON));

        CaptureResult r = ziina.capturePayIn("pi_1", TEN_AED);

        assertEquals(CaptureStatus.COMPLETED, r.status());
        assertEquals("pi_1", r.captureId());
        assertEquals(TEN_AED, r.captured());
    }

    @Test
    void intentStatusesMapToCaptureStatuses() throws Exception {
        ObjectMapper m = new ObjectMapper();
        assertEquals(CaptureStatus.PENDING, ziina.toCaptureResult(m.readTree("{\"id\":\"a\",\"status\":\"pending\"}")).status());
        assertEquals(CaptureStatus.PENDING,
                ziina.toCaptureResult(m.readTree("{\"id\":\"a\",\"status\":\"requires_user_action\"}")).status());
        assertEquals(CaptureStatus.PENDING,
                ziina.toCaptureResult(m.readTree("{\"id\":\"a\",\"status\":\"requires_payment_instrument\"}")).status());
        assertEquals(CaptureStatus.FAILED, ziina.toCaptureResult(m.readTree("{\"id\":\"a\",\"status\":\"canceled\"}")).status());
        CaptureResult failed = ziina.toCaptureResult(
                m.readTree("{\"id\":\"a\",\"status\":\"failed\",\"latest_error\":{\"message\":\"Card declined\"}}"));
        assertEquals(CaptureStatus.FAILED, failed.status());
        assertEquals("Payment failed at Ziina (Card declined)", failed.failureReason());
    }

    @Test
    void amountsGoInMinorUnits() {
        assertEquals(200, ZiinaAdapter.minorUnits(new Money(new BigDecimal("2"), "AED")));
        assertEquals(1050, ZiinaAdapter.minorUnits(TEN_AED));
        assertThrows(ApiException.class, () -> ZiinaAdapter.minorUnits(new Money(new BigDecimal("1.005"), "AED")));
    }

    // ------------------------------------------------------------------ webhooks

    private static final String COMPLETED = """
            {"event":"payment_intent.status.updated","data":{"id":"pi_1","status":"completed","amount":1050,"currency_code":"AED"}}""";

    @Test
    void aSignedCompletedEventCompletesThePayIn() {
        Optional<RailEvent> e = ziina.verifyWebhook(Map.of("X-Hmac-Signature", ZiinaAdapter.hmac(SECRET, COMPLETED)), COMPLETED);

        assertTrue(e.isPresent());
        assertEquals(EventKind.PAYIN_COMPLETED, e.get().kind());
        assertEquals("pi_1", e.get().providerReference());
        assertEquals(TEN_AED, e.get().amount());
        assertEquals("ziina-pi_1-completed", e.get().eventId());
    }

    @Test
    void aFailedEventFailsThePayIn() {
        String body = """
                {"event":"payment_intent.status.updated","data":{"id":"pi_1","status":"failed"}}""";
        Optional<RailEvent> e = ziina.verifyWebhook(Map.of("x-hmac-signature", ZiinaAdapter.hmac(SECRET, body)), body);
        assertEquals(EventKind.PAYIN_FAILED, e.orElseThrow().kind());
    }

    @Test
    void inProgressAndOtherEventsAreIgnored() {
        String pending = """
                {"event":"payment_intent.status.updated","data":{"id":"pi_1","status":"pending"}}""";
        String refund = """
                {"event":"refund.status.updated","data":{"id":"rf_1","status":"completed"}}""";
        assertTrue(ziina.verifyWebhook(Map.of("x-hmac-signature", ZiinaAdapter.hmac(SECRET, pending)), pending).isEmpty());
        assertTrue(ziina.verifyWebhook(Map.of("x-hmac-signature", ZiinaAdapter.hmac(SECRET, refund)), refund).isEmpty());
    }

    @Test
    void aWrongOrMissingSignatureIsRejected() {
        assertThrows(WebhookRejectedException.class, () -> ziina.verifyWebhook(Map.of(), COMPLETED));
        assertThrows(WebhookRejectedException.class,
                () -> ziina.verifyWebhook(Map.of("x-hmac-signature", ZiinaAdapter.hmac("other", COMPLETED)), COMPLETED));
        String tampered = COMPLETED.replace("1050", "105000");
        assertThrows(WebhookRejectedException.class,
                () -> ziina.verifyWebhook(Map.of("x-hmac-signature", ZiinaAdapter.hmac(SECRET, COMPLETED)), tampered));
    }
}
