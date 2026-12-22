package com.vbank.rail.mock;

import com.vbank.rail.PaymentRailAdapter;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Local-development stand-in for a provider (app.dev-tools.enabled=true). Moves no real money and is reported as
 * simulated. "Approving" is just opening the approval URL, which is our own return URL, so the full top-up flow
 * (start, approve, capture, ledger) can be exercised without PayPal keys.
 */
@Component
@ConditionalOnProperty(name = "app.dev-tools.enabled", havingValue = "true")
public class MockRailAdapter implements PaymentRailAdapter {

    @Override
    public String code() {
        return "MOCK";
    }

    @Override
    public String displayName() {
        return "Test money (simulated)";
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
        return Set.of("USD", "ZWG", "AED", "ZAR", "GBP", "SAR", "CNY", "JPY", "RUB");
    }

    @Override
    public boolean simulated() {
        return true;
    }

    @Override
    public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl) {
        String ref = "MOCK-" + UUID.randomUUID();
        return new PayInSession(ref, returnUrl + (returnUrl.contains("?") ? "&" : "?") + "token=" + ref);
    }

    @Override
    public CaptureResult capturePayIn(String providerReference, Money expected) {
        // The capture id is derived from the reference, so capturing again returns the same capture.
        return new CaptureResult(CaptureStatus.COMPLETED, "CAP-" + providerReference, expected, null);
    }

    @Override
    public Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody) {
        throw new WebhookRejectedException("The mock rail does not send webhooks");
    }
}
