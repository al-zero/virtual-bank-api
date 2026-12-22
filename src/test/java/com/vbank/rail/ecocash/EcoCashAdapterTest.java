package com.vbank.rail.ecocash;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.rail.PaymentRailAdapter.CaptureStatus;
import com.vbank.rail.PaymentRailAdapter.EventKind;
import com.vbank.rail.PaymentRailAdapter.Money;
import com.vbank.rail.PaymentRailAdapter.PayInMethod;
import com.vbank.rail.PaymentRailAdapter.PayoutStatus;
import com.vbank.rail.PaymentRailAdapter.WebhookRejectedException;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class EcoCashAdapterTest {
    private static final String PAY = "https://developers.ecocash.co.zw/sandbox/payment/v1";
    private static final String SVC = "https://developers.ecocash.co.zw/api/serviceRequest";
    private static final Money FIVE_USD = new Money(new BigDecimal("5.00"), "USD");
    private static final String ID = "3f2b8c1e-5d6a-4b7c-9e8f-0a1b2c3d4e5f";

    private MockRestServiceServer server;
    private EcoCashAdapter ecocash;

    @BeforeEach
    void setUp() {
        AppProperties.EcoCash cfg = new AppProperties.EcoCash(true, PAY, "pay-user", "pay-pass", "012345", "0000",
                "263771000000", "Virtual Bank", "ECOCASH", "VBANK01", "Harare", SVC, "epg_client", "client-secret",
                "sandbox-api-user", "ENC(pw)", "800004", "12", Set.of("USD", "ZWG"));
        AppProperties props = new AppProperties("https://bank.example", null, null, null, null, null, null, null,
                new AppProperties.Rails(null, null, cfg, null, null), null, null, null);
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        ecocash = new EcoCashAdapter(props, builder, new ObjectMapper());
    }

    @Test
    void describesItselfAsAPhoneRailForUsdAndZwg() {
        assertEquals(PayInMethod.PHONE, ecocash.payInMethod());
        assertTrue(ecocash.canPayOut());
        assertEquals(Set.of("USD", "ZWG"), ecocash.currencies());
    }

    @Test
    void chargesTheNumberAndHasNoApprovalPage() {
        server.expect(requestTo(PAY + "/transactions/amount/"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Basic cGF5LXVzZXI6cGF5LXBhc3M="))
                .andExpect(jsonPath("$.clientCorrelator").value(ID))
                .andExpect(jsonPath("$.tranType").value("MER"))
                .andExpect(jsonPath("$.endUserId").value("772000001"))
                .andExpect(jsonPath("$.paymentAmount.charginginformation.amount").value(5.0))
                .andExpect(jsonPath("$.paymentAmount.charginginformation.currency").value("USD"))
                .andExpect(jsonPath("$.merchantCode").value("012345"))
                .andExpect(jsonPath("$.merchantPin").value("0000"))
                .andExpect(jsonPath("$.notifyUrl").value("https://bank.example/api/v1/webhooks/ecocash"))
                .andRespond(withSuccess("""
                        {"clientCorrelator":"%s","endUserId":"772000001","ecocashReference":"MP231113.1200.A00001",
                         "transactionOperationStatus":"Charged","responseCode":"00"}""".formatted(ID), MediaType.APPLICATION_JSON));

        var session = ecocash.startPayIn(ID, FIVE_USD, "r", "c", "263772000001");

        assertEquals(ID, session.providerReference());
        assertNull(session.approvalUrl());
        server.verify();
    }

    @Test
    void aRefusedChargeTellsWhy() {
        server.expect(requestTo(PAY + "/transactions/amount/"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"responseCode\":\"51\",\"responseMessage\":\"Insufficient funds\"}"));

        ApiException e = assertThrows(ApiException.class, () -> ecocash.startPayIn(ID, FIVE_USD, "r", "c", "263772000001"));
        assertEquals("RAIL_REJECTED", e.getCode());
        assertTrue(e.getMessage().contains("Insufficient funds"));
    }

    @Test
    void theLookupSaysWhetherTheCustomerPaid() {
        server.expect(requestTo(PAY + "/772000001/transactions/amount/" + ID))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"clientCorrelator":"%s","ecocashReference":"MP231113.1200.A00001",
                         "transactionOperationStatus":"Charged","responseCode":"00"}""".formatted(ID), MediaType.APPLICATION_JSON));
        server.expect(requestTo(PAY + "/772000001/transactions/amount/" + ID))
                .andRespond(withSuccess("{\"transactionOperationStatus\":\"PENDING SUBSCRIBER VALIDATION\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(PAY + "/772000001/transactions/amount/" + ID))
                .andRespond(withSuccess("{\"transactionOperationStatus\":\"FAILED\"}", MediaType.APPLICATION_JSON));

        var paid = ecocash.capturePayIn(ID, FIVE_USD, "263772000001");
        assertEquals(CaptureStatus.COMPLETED, paid.status());
        assertEquals("MP231113.1200.A00001", paid.captureId());
        assertEquals(FIVE_USD, paid.captured());
        assertEquals(CaptureStatus.PENDING, ecocash.capturePayIn(ID, FIVE_USD, "263772000001").status());
        assertEquals(CaptureStatus.FAILED, ecocash.capturePayIn(ID, FIVE_USD, "263772000001").status());
    }

    @Test
    void aPayoutIsLookedUpFirstThenSentOnce() {
        long ref = EcoCashAdapter.numericReference(ID);
        server.expect(requestTo(SVC))
                .andExpect(header("X-Client-Id", "epg_client"))
                .andExpect(jsonPath("$.serviceType").value("EXTERNALTRANSACTIONLOOKUP"))
                .andExpect(jsonPath("$.externalTransactionId").value(Long.toString(ref)))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"responseCode\":\"888803\",\"status\":\"400\"}"));
        server.expect(requestTo(SVC))
                .andExpect(header("X-Client-Secret", "client-secret"))
                .andExpect(jsonPath("$.serviceType").value("MERCHTOSUBV2"))
                .andExpect(jsonPath("$.externalReference").value(ref))
                .andExpect(jsonPath("$.amount").value("5.00"))
                .andExpect(jsonPath("$.currency").value("USD"))
                .andExpect(jsonPath("$.msisdn").value("263777000000"))
                .andExpect(jsonPath("$.password").value("ENC(pw)"))
                .andExpect(jsonPath("$.channelCode").value("800004"))
                .andExpect(jsonPath("$.walletId").value("12"))
                .andRespond(withSuccess("{\"transactionId\":\"CP261113.1200.T1\",\"responseCode\":\"00\",\"status\":\"200\"}",
                        MediaType.APPLICATION_JSON));

        var r = ecocash.payOut(ID, FIVE_USD, "263777000000", "Withdrawal");

        assertEquals(PayoutStatus.COMPLETED, r.status());
        assertEquals(Long.toString(ref), r.providerReference());
        server.verify();
    }

    @Test
    void aRetriedPayoutThatAlreadyWentThroughIsNotSentAgain() {
        server.expect(requestTo(SVC))
                .andExpect(jsonPath("$.serviceType").value("EXTERNALTRANSACTIONLOOKUP"))
                .andRespond(withSuccess("{\"statusCode\":\"TS\",\"transactionId\":\"CP1\",\"responseCode\":\"00\"}",
                        MediaType.APPLICATION_JSON));

        assertEquals(PayoutStatus.COMPLETED, ecocash.payOut(ID, FIVE_USD, "263777000000", "Withdrawal").status());
        server.verify(); // only the lookup: no second MERCHTOSUBV2
    }

    @Test
    void aPayoutToANumberEcoCashRefusesFailsSoTheMoneyCanGoBack() {
        server.expect(requestTo(SVC)).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON).body("{\"responseCode\":\"888803\"}"));
        server.expect(requestTo(SVC)).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON).body("{\"responseCode\":\"IC50103\"}"));

        var r = ecocash.payOut(ID, FIVE_USD, "263777000001", "Withdrawal");

        assertEquals(PayoutStatus.FAILED, r.status());
        assertTrue(r.failureReason().contains("not whitelisted"));
    }

    @Test
    void anUnclearPayoutAnswerIsNotTreatedAsFailed() {
        server.expect(requestTo(SVC)).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON).body("{\"responseCode\":\"888803\"}"));
        server.expect(requestTo(SVC)).andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT));

        ApiException e = assertThrows(ApiException.class, () -> ecocash.payOut(ID, FIVE_USD, "263777000000", "Withdrawal"));
        assertEquals("RAIL_UNAVAILABLE", e.getCode());
    }

    @Test
    void aNotificationIsOnlyAHintToLookTheChargeUp() {
        var e = ecocash.verifyWebhook(Map.of(), "{\"clientCorrelator\":\"" + ID + "\",\"transactionOperationStatus\":\"Charged\"}")
                .orElseThrow();
        assertEquals(EventKind.PAYIN_APPROVED, e.kind(), "the handler then looks the charge up itself");
        assertEquals(ID, e.providerReference());
        assertThrows(WebhookRejectedException.class, () -> ecocash.verifyWebhook(Map.of(), "{}"));
    }

    @Test
    void numericReferencesAreStableTenDigitNumbers() {
        long a = EcoCashAdapter.numericReference(ID);
        assertEquals(a, EcoCashAdapter.numericReference(ID));
        assertEquals(10, Long.toString(a).length());
        assertNotEquals(a, EcoCashAdapter.numericReference(UUID.randomUUID().toString()));
    }
}
