package com.vbank.fx;

import com.fasterxml.jackson.databind.JsonNode;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Mid-market exchange rates, as units of each currency per 1 USD.
 *
 * <p>Live rates come from a public rate feed (open.er-api.com by default, no key; refreshed daily by the provider)
 * and are cached. If the feed cannot be reached and nothing usable is cached, pegged currencies fall back to their
 * official peg (AED: 3.6725 per USD since 1997). A currency with neither cannot be converted.
 */
@Component
public class FxRates {
    private static final Logger log = LoggerFactory.getLogger(FxRates.class);
    /** Cached live rates are still used, when the feed is down, for this long. */
    static final Duration STALE_LIMIT = Duration.ofHours(36);

    public static final String LIVE = "LIVE";
    public static final String PEG = "PEG";

    /** 1 {@code from} = {@code rate} {@code to}. */
    public record Rate(String from, String to, BigDecimal rate, String source, Instant asOf) {}

    private final AppProperties.Fx config;
    private final RestClient http;
    private final Clock clock;

    private Map<String, BigDecimal> cached = Map.of();
    private Instant cachedAsOf;
    private Instant fetchedAt = Instant.EPOCH;

    public FxRates(AppProperties props, RestClient.Builder builder, Clock clock) {
        this.config = props.fx();
        this.http = builder.build();
        this.clock = clock;
    }

    public Rate rate(String from, String to) {
        if (from.equals(to)) {
            return new Rate(from, to, BigDecimal.ONE, LIVE, clock.instant());
        }
        Snapshot s = snapshot();
        BigDecimal perUsdFrom = s.perUsd(from);
        BigDecimal perUsdTo = s.perUsd(to);
        if (perUsdFrom == null || perUsdTo == null) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "FX_RATE_UNAVAILABLE",
                    "We can't get an exchange rate for " + from + " to " + to + " right now. Try again shortly.");
        }
        BigDecimal rate = perUsdTo.divide(perUsdFrom, MathContext.DECIMAL64).setScale(8, RoundingMode.HALF_EVEN);
        // A converted pair is only as live as its weaker side.
        String source = s.live(from) && s.live(to) ? LIVE : PEG;
        return new Rate(from, to, rate, source, source.equals(LIVE) ? s.asOf() : clock.instant());
    }

    /** Live rates where available, pegs for the rest. */
    private record Snapshot(Map<String, BigDecimal> live, Instant asOf, Map<String, BigDecimal> pegs) {
        BigDecimal perUsd(String ccy) {
            if ("USD".equals(ccy)) return BigDecimal.ONE;
            BigDecimal r = live.get(ccy);
            return r != null ? r : pegs.get(ccy);
        }

        boolean live(String ccy) {
            return "USD".equals(ccy) || live.containsKey(ccy);
        }
    }

    private synchronized Snapshot snapshot() {
        Instant now = clock.instant();
        if (Duration.between(fetchedAt, now).compareTo(Duration.ofMinutes(config.cacheMinutes())) >= 0) {
            fetchedAt = now; // also after a failure, so a dead feed is not called on every request
            try {
                fetch();
            } catch (RuntimeException e) {
                log.warn("Exchange rate feed failed: {}", e.getMessage());
            }
        }
        Map<String, BigDecimal> live = cachedAsOf != null && Duration.between(cachedAsOf, now).compareTo(STALE_LIMIT) < 0
                ? cached : Map.of();
        Map<String, BigDecimal> pegs = config.pegs() == null ? Map.of() : config.pegs();
        return new Snapshot(live, cachedAsOf, pegs);
    }

    private void fetch() {
        JsonNode res;
        try {
            res = http.get().uri(config.rateUrl()).retrieve().body(JsonNode.class);
        } catch (RestClientException e) {
            throw new IllegalStateException("rate feed unreachable: " + e.getMessage(), e);
        }
        if (res == null || !"success".equals(res.path("result").asText()) || !"USD".equals(res.path("base_code").asText())) {
            throw new IllegalStateException("rate feed returned no USD rates");
        }
        Map<String, BigDecimal> rates = new HashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = res.path("rates").fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            if (e.getValue().isNumber() && e.getValue().decimalValue().signum() > 0) {
                rates.put(e.getKey(), e.getValue().decimalValue());
            }
        }
        long updated = res.path("time_last_update_unix").asLong(0);
        cached = Map.copyOf(rates);
        cachedAsOf = updated > 0 ? Instant.ofEpochSecond(updated) : clock.instant();
    }
}
