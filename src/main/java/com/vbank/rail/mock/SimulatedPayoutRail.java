package com.vbank.rail.mock;

import com.vbank.config.AppProperties;
import com.vbank.rail.PaymentRailAdapter;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * T39: withdrawals for rails that have no payout API (EcoCash, Square, Tap, ...). Clearly labelled as simulated:
 * the ledger moves the money out exactly like a real payout, so balances, limits and reconciliation behave the
 * same, but nothing reaches the destination. Swapped for a real adapter when a provider can pay out.
 */
@Component
@ConditionalOnProperty(name = "app.rails.simulated-payout.enabled", havingValue = "true")
public class SimulatedPayoutRail implements PaymentRailAdapter {
    private final Set<String> currencies;

    public SimulatedPayoutRail(AppProperties props) {
        Set<String> configured = props.rails().simulatedPayout().currencies();
        this.currencies = configured == null || configured.isEmpty() ? Set.of("USD") : Set.copyOf(configured);
    }

    @Override
    public String code() {
        return "SIMULATED";
    }

    @Override
    public String displayName() {
        return "Simulated payout";
    }

    @Override
    public boolean canPayIn() {
        return false;
    }

    @Override
    public boolean canPayOut() {
        return true;
    }

    @Override
    public Set<String> currencies() {
        return currencies;
    }

    @Override
    public boolean simulated() {
        return true;
    }

    @Override
    public PayInSession startPayIn(String requestId, Money amount, String returnUrl, String cancelUrl) {
        throw new UnsupportedOperationException("Simulated payout rail does not take money in");
    }

    @Override
    public CaptureResult capturePayIn(String providerReference, Money expected) {
        throw new UnsupportedOperationException("Simulated payout rail does not take money in");
    }

    /** Always succeeds at once; the reference is derived from the request id, so repeating it changes nothing. */
    @Override
    public PayoutResult payOut(String requestId, Money amount, String destination, String note) {
        return new PayoutResult(PayoutStatus.COMPLETED, "SIM-" + requestId, "SIMULATED", null);
    }

    @Override
    public PayoutResult payoutStatus(String providerReference) {
        return new PayoutResult(PayoutStatus.COMPLETED, providerReference, "SIMULATED", null);
    }

    @Override
    public Optional<RailEvent> verifyWebhook(Map<String, String> headers, String rawBody) {
        throw new WebhookRejectedException("The simulated payout rail does not send webhooks");
    }
}
