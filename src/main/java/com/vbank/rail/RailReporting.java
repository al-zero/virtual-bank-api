package com.vbank.rail;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * The bank's own account at a provider, for operators: what it holds and what moved through it.
 * Optional: a rail implements this only if the provider has a reporting API.
 */
public interface RailReporting {

    String code();

    List<ProviderBalance> balances();

    /** Newest first. Providers may list transactions with a delay (PayPal: up to about 3 hours). */
    List<ProviderTransaction> transactions(Instant from, Instant to);

    /** {@code asOf}: when the provider last updated these figures (PayPal refreshes its reports in batches). */
    record ProviderBalance(String currency, boolean primary, BigDecimal total, BigDecimal available,
                           BigDecimal withheld, Instant asOf) {}

    /**
     * @param customId what we sent with the payment (our top-up id), so it can be matched to a top-up
     * @param fee      the provider's fee, as a negative amount
     */
    record ProviderTransaction(String id, String type, String status, BigDecimal amount, String currency,
                               BigDecimal fee, String payerName, String payerEmail, String customId, Instant at) {}
}
