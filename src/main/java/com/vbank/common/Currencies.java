package com.vbank.common;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Map;
import org.springframework.http.HttpStatus;

/** How many decimals each currency has: 2 for most, none for the Japanese yen. */
public final class Currencies {
    private static final int DEFAULT_DECIMALS = 2;

    private Currencies() {}

    public static int decimals(String currency) {
        try {
            int digits = Currency.getInstance(currency).getDefaultFractionDigits();
            return digits < 0 ? DEFAULT_DECIMALS : digits;
        } catch (IllegalArgumentException e) {
            return DEFAULT_DECIMALS; // newer than this JDK's list, e.g. ZWG
        }
    }

    /** Refuses amounts the currency cannot hold, e.g. 10.50 yen. Null is left to the caller's own checks. */
    public static void requirePrecision(BigDecimal amount, String currency) {
        int decimals = decimals(currency);
        if (amount != null && amount.stripTrailingZeros().scale() > decimals) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AMOUNT", decimals == 0
                    ? currency + " has no decimals. Enter a whole amount"
                    : "Enter an amount with at most " + decimals + " decimals", Map.of("decimals", decimals));
        }
    }

    /** "1500" for yen, "1500.00" for dollars. */
    public static String plain(BigDecimal amount, String currency) {
        return amount.setScale(decimals(currency), RoundingMode.HALF_UP).toPlainString();
    }
}
