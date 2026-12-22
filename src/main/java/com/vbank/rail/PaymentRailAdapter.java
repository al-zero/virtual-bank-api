package com.vbank.rail;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One external payment provider (PayPal, EcoCash, ...). The rest of the bank only talks to rails through this
 * interface, so a provider can be added, swapped for a mock or switched off without touching the ledger.
 *
 * <p>Money never moves from rail to rail directly: a pay-in credits the user's virtual account, and a payout
 * debits it. Rails without an API for one direction say so through {@link #canPayIn()} and {@link #canPayOut()}.
 */
public interface PaymentRailAdapter {

    /** Upper-case code stored on rail_transfers and used in URLs, e.g. PAYPAL. */
    String code();

    /** Name shown to users. */
    String displayName();

    boolean canPayIn();

    boolean canPayOut();

    /** Currencies this rail can move. */
    Set<String> currencies();

    /** The smallest pay-in the provider accepts in this currency, if it has one (Ziina: 2 AED). */
    default Optional<BigDecimal> minimumPayIn(String currency) {
        return Optional.empty();
    }

    /** True for stand-ins that move no real money, so clients can label them. */
    default boolean simulated() {
        return false;
    }

    /**
     * Starts a pay-in. The user finishes it at {@link PayInSession#approvalUrl()}; the provider then sends them
     * back to {@code returnUrl} (or {@code cancelUrl}).
     *
     * @param requestId our id for this attempt, sent as the provider's idempotency key where supported
     */
    PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl);

    /** Takes the money for an approved pay-in. Safe to call again for one that is already captured. */
    CaptureResult capturePayIn(String providerReference, Money expected);

    /** How the customer approves a pay-in: on the provider's web page, or on their phone (USSD/PIN prompt). */
    default PayInMethod payInMethod() {
        return PayInMethod.REDIRECT;
    }

    /**
     * Starts a pay-in for a PHONE rail: {@code payer} is the customer's mobile number (263XXXXXXXXX). There is no
     * approval page, so {@link PayInSession#approvalUrl()} is null and the result is read with
     * {@link #capturePayIn(String, Money, String)}. REDIRECT rails ignore {@code payer}.
     */
    default PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl, String payer) {
        return startPayIn(requestId, amount, returnUrl, cancelUrl);
    }

    /** As {@link #capturePayIn(String, Money)}, for rails that need the payer to look a payment up. */
    default CaptureResult capturePayIn(String providerReference, Money expected, String payer) {
        return capturePayIn(providerReference, expected);
    }

    /** What a payout needs from the user, so clients can ask for it: EMAIL (a PayPal email) or TEXT. */
    default PayoutDestination payoutDestination() {
        return PayoutDestination.TEXT;
    }

    /**
     * Sends money out. Must be idempotent on {@code requestId}: calling again with the same id (after a timeout,
     * say) returns the first payout instead of paying twice.
     */
    default PayoutResult payOut(String requestId, Money amount, String destination, String note) {
        throw new UnsupportedOperationException(code() + " cannot pay out");
    }

    /** The current state of a payout started earlier. */
    default PayoutResult payoutStatus(String providerReference) {
        throw new UnsupportedOperationException(code() + " cannot pay out");
    }

    /** As {@link #payoutStatus(String)}, for rails that need the payout's details to look it up. */
    default PayoutResult payoutStatus(String providerReference, Money amount, String destination) {
        return payoutStatus(providerReference);
    }

    /**
     * Checks that a webhook really came from the provider and turns it into a {@link RailEvent}.
     * Returns empty for event types this bank does not act on.
     *
     * @throws WebhookRejectedException when the signature does not verify
     */
    Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody);

    record Money(BigDecimal amount, String currency) {}

    record PayInSession(String providerReference, String approvalUrl) {}

    /** EMAIL: a PayPal-style email. PHONE: a mobile wallet number. TEXT: anything (simulated payouts). */
    enum PayoutDestination { EMAIL, PHONE, TEXT }

    enum PayInMethod { REDIRECT, PHONE }

    /** COMPLETED: the money left. FAILED: it did not and never will (refund the customer). PENDING: not decided yet. */
    enum PayoutStatus { COMPLETED, PENDING, FAILED }

    /** {@code providerStatus} is the provider's own word, e.g. UNCLAIMED (sent, recipient has not accepted yet). */
    record PayoutResult(PayoutStatus status, String providerReference, String providerStatus, String failureReason) {}

    enum CaptureStatus { COMPLETED, PENDING, FAILED }

    /** {@code captured} is what the provider actually took, which is checked against what was asked for. */
    record CaptureResult(CaptureStatus status, String captureId, Money captured, String failureReason) {}

    enum EventKind {
        /** The user approved; the money can now be captured. */
        PAYIN_APPROVED,
        /** The provider took the money. */
        PAYIN_COMPLETED,
        /** The provider refused or reversed the payment before it completed. */
        PAYIN_FAILED,
        /** A payout's state changed; the handler asks the rail for the current state. */
        PAYOUT_UPDATED
    }

    record RailEvent(String eventId, String eventType, EventKind kind, String providerReference, String captureId,
                     Money amount) {}

    class WebhookRejectedException extends RuntimeException {
        public WebhookRejectedException(String message) {
            super(message);
        }
    }
}
