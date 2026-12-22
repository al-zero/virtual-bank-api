package com.vbank.rail.paypal;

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
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class PayPalAdapterTest {
    private static final String BASE = "https://api-m.sandbox.paypal.com";
    private static final Money TEN_USD = new Money(new BigDecimal("10.00"), "USD");

    private MockRestServiceServer server;
    private PayPalAdapter paypal;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties(null, null, null, null, null, null, null, null,
                new AppProperties.Rails(new AppProperties.PayPal(true, BASE, "client", "secret", "WH-1",
                        Set.of("USD"), "Virtual Bank"), null, null, null, null), null, null, null);
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        paypal = new PayPalAdapter(props, builder, new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-11-13T10:00:00Z"), ZoneOffset.UTC));
    }

    private void expectToken() {
        server.expect(requestTo(BASE + "/v1/oauth2/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Basic Y2xpZW50OnNlY3JldA=="))
                .andExpect(content().string("grant_type=client_credentials"))
                .andRespond(withSuccess("{\"access_token\":\"TOKEN\",\"expires_in\":32400}", MediaType.APPLICATION_JSON));
    }

    @Test
    void createsAnOrderAndReturnsTheApprovalLink() {
        expectToken();
        server.expect(requestTo(BASE + "/v2/checkout/orders"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer TOKEN"))
                .andExpect(header("PayPal-Request-Id", "rt-1"))
                .andExpect(jsonPath("$.intent").value("CAPTURE"))
                .andExpect(jsonPath("$.purchase_units[0].amount.value").value("10.00"))
                .andExpect(jsonPath("$.purchase_units[0].amount.currency_code").value("USD"))
                .andExpect(jsonPath("$.purchase_units[0].custom_id").value("rt-1"))
                .andExpect(jsonPath("$.payment_source.paypal.experience_context.return_url").value("https://bank/return"))
                .andRespond(withSuccess("""
                        {"id":"ORDER-1","status":"PAYER_ACTION_REQUIRED","links":[
                          {"href":"https://api-m.sandbox.paypal.com/v2/checkout/orders/ORDER-1","rel":"self"},
                          {"href":"https://www.sandbox.paypal.com/checkoutnow?token=ORDER-1","rel":"payer-action"}]}
                        """, MediaType.APPLICATION_JSON));

        PayInSession s = paypal.startPayIn("rt-1", TEN_USD, "https://bank/return", "https://bank/cancel");

        assertEquals("ORDER-1", s.providerReference());
        assertEquals("https://www.sandbox.paypal.com/checkoutnow?token=ORDER-1", s.approvalUrl());
        server.verify();
    }

    @Test
    void reusesTheTokenUntilItExpires() {
        server.expect(ExpectedCount.once(), requestTo(BASE + "/v1/oauth2/token"))
                .andRespond(withSuccess("{\"access_token\":\"TOKEN\",\"expires_in\":32400}", MediaType.APPLICATION_JSON));
        assertEquals("TOKEN", paypal.token());
        assertEquals("TOKEN", paypal.token());
        server.verify();
    }

    @Test
    void captureReturnsWhatPayPalActuallyTook() {
        expectToken();
        server.expect(requestTo(BASE + "/v2/checkout/orders/ORDER-1/capture"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("PayPal-Request-Id", "capture-ORDER-1"))
                .andRespond(withSuccess("""
                        {"id":"ORDER-1","status":"COMPLETED","purchase_units":[{"payments":{"captures":[
                          {"id":"CAP-9","status":"COMPLETED","amount":{"currency_code":"USD","value":"10.00"}}]}}]}
                        """, MediaType.APPLICATION_JSON));

        CaptureResult r = paypal.capturePayIn("ORDER-1", TEN_USD);

        assertEquals(CaptureStatus.COMPLETED, r.status());
        assertEquals("CAP-9", r.captureId());
        assertEquals(0, r.captured().amount().compareTo(new BigDecimal("10.00")));
        assertEquals("USD", r.captured().currency());
    }

    @Test
    void anAlreadyCapturedOrderIsReadInsteadOfFailing() {
        expectToken();
        server.expect(requestTo(BASE + "/v2/checkout/orders/ORDER-1/capture"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON).body("""
                        {"name":"UNPROCESSABLE_ENTITY","details":[{"issue":"ORDER_ALREADY_CAPTURED"}]}
                        """));
        server.expect(requestTo(BASE + "/v2/checkout/orders/ORDER-1"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"id":"ORDER-1","status":"COMPLETED","purchase_units":[{"payments":{"captures":[
                          {"id":"CAP-9","status":"COMPLETED","amount":{"currency_code":"USD","value":"10.00"}}]}}]}
                        """, MediaType.APPLICATION_JSON));

        assertEquals("CAP-9", paypal.capturePayIn("ORDER-1", TEN_USD).captureId());
        server.verify();
    }

    @Test
    void anUnapprovedOrderIsStillPending() {
        expectToken();
        server.expect(requestTo(BASE + "/v2/checkout/orders/ORDER-1/capture"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"details\":[{\"issue\":\"ORDER_NOT_APPROVED\"}]}"));

        assertEquals(CaptureStatus.PENDING, paypal.capturePayIn("ORDER-1", TEN_USD).status());
    }

    @Test
    void paypalDownIsReportedAsUnavailable() {
        expectToken();
        server.expect(requestTo(BASE + "/v2/checkout/orders/ORDER-1/capture"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        ApiException e = assertThrows(ApiException.class, () -> paypal.capturePayIn("ORDER-1", TEN_USD));
        assertEquals("RAIL_UNAVAILABLE", e.getCode());
    }

    private static final String CAPTURE_COMPLETED = """
            {"id":"WH-EVT-1","event_type":"PAYMENT.CAPTURE.COMPLETED","resource":{"id":"CAP-9","status":"COMPLETED",
             "amount":{"currency_code":"USD","value":"10.00"},
             "supplementary_data":{"related_ids":{"order_id":"ORDER-1"}}}}""";

    private static Map<String, String> signedHeaders() {
        return Map.of("PAYPAL-AUTH-ALGO", "SHA256withRSA", "PAYPAL-CERT-URL", "https://api.paypal.com/cert.pem",
                "PAYPAL-TRANSMISSION-ID", "t-1", "PAYPAL-TRANSMISSION-SIG", "sig",
                "PAYPAL-TRANSMISSION-TIME", "2026-11-13T10:00:00Z");
    }

    @Test
    void verifiesTheWebhookWithPayPalAndSendsTheBodyUnchanged() {
        expectToken();
        server.expect(requestTo(BASE + "/v1/notifications/verify-webhook-signature"))
                .andExpect(jsonPath("$.webhook_id").value("WH-1"))
                .andExpect(jsonPath("$.transmission_id").value("t-1"))
                .andExpect(jsonPath("$.webhook_event.id").value("WH-EVT-1"))
                .andExpect(content().string(org.hamcrest.Matchers.endsWith(",\"webhook_event\":" + CAPTURE_COMPLETED + "}")))
                .andRespond(withSuccess("{\"verification_status\":\"SUCCESS\"}", MediaType.APPLICATION_JSON));

        Optional<RailEvent> e = paypal.verifyWebhook(signedHeaders(), CAPTURE_COMPLETED);

        assertTrue(e.isPresent());
        assertEquals(EventKind.PAYIN_COMPLETED, e.get().kind());
        assertEquals("ORDER-1", e.get().providerReference());
        assertEquals("CAP-9", e.get().captureId());
        assertEquals("WH-EVT-1", e.get().eventId());
    }

    @Test
    void rejectsAWebhookPayPalDoesNotVouchFor() {
        expectToken();
        server.expect(requestTo(BASE + "/v1/notifications/verify-webhook-signature"))
                .andRespond(withSuccess("{\"verification_status\":\"FAILURE\"}", MediaType.APPLICATION_JSON));

        assertThrows(WebhookRejectedException.class, () -> paypal.verifyWebhook(signedHeaders(), CAPTURE_COMPLETED));
    }

    @Test
    void rejectsAWebhookWithoutSignatureHeadersWithoutCallingPayPal() {
        assertThrows(WebhookRejectedException.class, () -> paypal.verifyWebhook(Map.of(), CAPTURE_COMPLETED));
        server.verify();
    }

    @Test
    void readsTheBusinessAccountBalances() {
        expectToken();
        server.expect(requestTo(BASE + "/v1/reporting/balances?currency_code=ALL"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"balances":[{"currency":"USD","primary":true,
                          "total_balance":{"currency_code":"USD","value":"19.11"},
                          "available_balance":{"currency_code":"USD","value":"19.11"},
                          "withheld_balance":{"currency_code":"USD","value":"0.00"}}],
                         "as_of_time":"2026-11-13T08:59:59Z"}
                        """, MediaType.APPLICATION_JSON));

        var b = paypal.balances();

        assertEquals(1, b.size());
        assertEquals("USD", b.get(0).currency());
        assertEquals(0, b.get(0).total().compareTo(new BigDecimal("19.11")));
        assertEquals(Instant.parse("2026-11-13T08:59:59Z"), b.get(0).asOf(), "PayPal's report time, as sent by the sandbox");
    }

    @Test
    void readsTransactionsWithFeesPayerAndOurTopUpId() {
        expectToken();
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(BASE + "/v1/reporting/transactions?start_date=")))
                .andExpect(requestTo(org.hamcrest.Matchers.containsString("%2B0000")))
                .andRespond(withSuccess("""
                        {"transaction_details":[
                          {"transaction_info":{"transaction_id":"TX-1","transaction_event_code":"T0006",
                            "transaction_initiation_date":"2026-11-13T09:58:30+0000",
                            "transaction_amount":{"currency_code":"USD","value":"7.00"},
                            "fee_amount":{"currency_code":"USD","value":"-0.70"},
                            "transaction_status":"S","custom_field":"rt-7"},
                           "payer_info":{"email_address":"buyer@personal.example.com",
                            "payer_name":{"given_name":"John","surname":"Doe"}}},
                          {"transaction_info":{"transaction_id":"TX-0","transaction_event_code":"T0400",
                            "transaction_initiation_date":"2026-11-12T08:00:00+0000",
                            "transaction_amount":{"currency_code":"USD","value":"-5.00"},
                            "transaction_status":"P"}}]}
                        """, MediaType.APPLICATION_JSON));

        var txs = paypal.transactions(Instant.parse("2026-10-14T00:00:00Z"), Instant.parse("2026-11-13T10:00:00Z"));

        assertEquals(2, txs.size());
        var first = txs.get(0);
        assertEquals("TX-1", first.id());
        assertEquals("Payment received", first.type());
        assertEquals("Completed", first.status());
        assertEquals(0, first.fee().compareTo(new BigDecimal("-0.70")));
        assertEquals("John Doe", first.payerName());
        assertEquals("rt-7", first.customId());
        assertEquals(Instant.parse("2026-11-13T09:58:30Z"), first.at());
        assertEquals("Withdrawal to bank", txs.get(1).type());
        assertEquals("Pending", txs.get(1).status());
    }

    @Test
    void explainsHowToSwitchOnReportingWhenPayPalRefuses() {
        expectToken();
        server.expect(requestTo(BASE + "/v1/reporting/balances?currency_code=ALL"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"name\":\"NOT_AUTHORIZED\"}"));
        // After the feature is switched on, the next call must fetch a fresh token with the new permission.
        expectToken();

        ApiException e = assertThrows(ApiException.class, () -> paypal.balances());
        assertEquals("RAIL_REPORTING_OFF", e.getCode());
        assertTrue(e.getMessage().contains("Transaction search"));

        assertEquals("TOKEN", paypal.token());
        server.verify();
    }

    @Test
    void sendsAPayoutToAnEmailOnceAndReportsItPending() {
        expectToken();
        server.expect(requestTo(BASE + "/v1/payments/payouts"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("PayPal-Request-Id", "payout-wd-1"))
                .andExpect(jsonPath("$.sender_batch_header.sender_batch_id").value("wd-1"))
                .andExpect(jsonPath("$.items[0].receiver").value("me@example.com"))
                .andExpect(jsonPath("$.items[0].amount.value").value("30.00"))
                .andExpect(jsonPath("$.items[0].amount.currency").value("USD"))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body("""
                        {"batch_header":{"payout_batch_id":"BATCH-9","batch_status":"PENDING"}}
                        """));

        var r = paypal.payOut("wd-1", new Money(new BigDecimal("30"), "USD"), "me@example.com", "Withdrawal");

        assertEquals(com.vbank.rail.PaymentRailAdapter.PayoutStatus.PENDING, r.status());
        assertEquals("BATCH-9", r.providerReference());
    }

    @Test
    void aPayoutPayPalRefusesOutrightFailsSoTheMoneyCanGoBack() {
        expectToken();
        server.expect(requestTo(BASE + "/v1/payments/payouts"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"name\":\"INSUFFICIENT_FUNDS\"}"));

        var r = paypal.payOut("wd-1", TEN_USD, "me@example.com", "Withdrawal");

        assertEquals(com.vbank.rail.PaymentRailAdapter.PayoutStatus.FAILED, r.status());
        assertTrue(r.failureReason().contains("not enough funds"));
    }

    @Test
    void aPayoutWithAnUnclearAnswerIsNotReportedAsFailed() {
        expectToken();
        server.expect(requestTo(BASE + "/v1/payments/payouts")).andRespond(withStatus(HttpStatus.BAD_GATEWAY));

        ApiException e = assertThrows(ApiException.class,
                () -> paypal.payOut("wd-1", TEN_USD, "me@example.com", "Withdrawal"));
        assertEquals("RAIL_UNAVAILABLE", e.getCode());
    }

    @Test
    void readsPayoutItemStatuses() {
        expectToken();
        for (String[] c : new String[][] {{"SUCCESS", "COMPLETED"}, {"UNCLAIMED", "PENDING"}, {"RETURNED", "FAILED"}}) {
            server.expect(requestTo(BASE + "/v1/payments/payouts/BATCH-9")).andRespond(withSuccess(
                    "{\"batch_header\":{\"batch_status\":\"SUCCESS\"},\"items\":[{\"transaction_status\":\"" + c[0] + "\"}]}",
                    MediaType.APPLICATION_JSON));
        }

        assertEquals("COMPLETED", paypal.payoutStatus("BATCH-9").status().name());
        var unclaimed = paypal.payoutStatus("BATCH-9");
        assertEquals("PENDING", unclaimed.status().name());
        assertEquals("UNCLAIMED", unclaimed.providerStatus());
        var returned = paypal.payoutStatus("BATCH-9");
        assertEquals("FAILED", returned.status().name());
        assertTrue(returned.failureReason().contains("returned"));
    }

    @Test
    void aPayoutWebhookPointsAtItsBatch() {
        String body = """
                {"id":"WH-2","event_type":"PAYMENT.PAYOUTS-ITEM.SUCCEEDED","resource":{"payout_item_id":"I-1",
                 "payout_batch_id":"BATCH-9","transaction_status":"SUCCESS"}}""";
        expectToken();
        server.expect(requestTo(BASE + "/v1/notifications/verify-webhook-signature"))
                .andRespond(withSuccess("{\"verification_status\":\"SUCCESS\"}", MediaType.APPLICATION_JSON));

        RailEvent e = paypal.verifyWebhook(signedHeaders(), body).orElseThrow();

        assertEquals(EventKind.PAYOUT_UPDATED, e.kind());
        assertEquals("BATCH-9", e.providerReference());
    }

    @Test
    void amountsAreSentWithTwoDecimals() {
        assertEquals("5.50", PayPalAdapter.value(new Money(new BigDecimal("5.5"), "USD")));
    }
}
