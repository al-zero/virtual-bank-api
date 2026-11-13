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

    /**
     * Checks that a webhook really came from the provider and turns it into a {@link RailEvent}.
     * Returns empty for event types this bank does not act on.
     *
     * @throws WebhookRejectedException when the signature does not verify
     */
    Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody);

    record Money(BigDecimal amount, String currency) {}

    record PayInSession(String providerReference, String approvalUrl) {}

    enum CaptureStatus { COMPLETED, PENDING, FAILED }

    /** {@code captured} is what the provider actually took, which is checked against what was asked for. */
    record CaptureResult(CaptureStatus status, String captureId, Money captured, String failureReason) {}

    enum EventKind {
        /** The user approved; the money can now be captured. */
        PAYIN_APPROVED,
        /** The provider took the money. */
        PAYIN_COMPLETED,
        /** The provider refused or reversed the payment before it completed. */
        PAYIN_FAILED
    }

    record RailEvent(String eventId, String eventType, EventKind kind, String providerReference, String captureId,
                     Money amount) {}

    class WebhookRejectedException extends RuntimeException {
        public WebhookRejectedException(String message) {
            super(message);
        }
    }
}
