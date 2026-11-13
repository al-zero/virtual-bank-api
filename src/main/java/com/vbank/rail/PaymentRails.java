package com.vbank.rail;

import com.vbank.common.ApiException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** All enabled rails, by code. A rail is enabled when its adapter bean exists (see each adapter's condition). */
@Component
public class PaymentRails {
    private final Map<String, PaymentRailAdapter> byCode;

    public PaymentRails(List<PaymentRailAdapter> adapters) {
        this.byCode = adapters.stream().collect(Collectors.toMap(PaymentRailAdapter::code, Function.identity()));
    }

    /** Display name for a rail code, e.g. for the PAYPAL system account in a history. */
    public java.util.Optional<String> displayName(String code) {
        return java.util.Optional.ofNullable(code == null ? null : byCode.get(code)).map(PaymentRailAdapter::displayName);
    }

    public Collection<PaymentRailAdapter> all() {
        return byCode.values();
    }

    public PaymentRailAdapter get(String code) {
        PaymentRailAdapter a = code == null ? null : byCode.get(code.toUpperCase());
        if (a == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RAIL_NOT_AVAILABLE", "That payment method is not available");
        }
        return a;
    }

    /** A rail that can send money out, in this currency. */
    public PaymentRailAdapter forPayOut(String code, String currency) {
        PaymentRailAdapter a = get(code);
        if (!a.canPayOut()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_NO_PAYOUT",
                    a.displayName() + " cannot be used to withdraw money");
        }
        if (!a.currencies().contains(currency)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_CURRENCY",
                    a.displayName() + " does not support " + currency,
                    Map.of("supported", List.copyOf(a.currencies())));
        }
        return a;
    }

    /** A rail that can take money in, in this currency. */
    public PaymentRailAdapter forPayIn(String code, String currency) {
        PaymentRailAdapter a = get(code);
        if (!a.canPayIn()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_NO_PAYIN",
                    a.displayName() + " cannot be used to add money");
        }
        if (!a.currencies().contains(currency)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RAIL_CURRENCY",
                    a.displayName() + " does not support " + currency,
                    Map.of("supported", List.copyOf(a.currencies())));
        }
        return a;
    }
}
