package com.vbank.common;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class CurrenciesTest {
    @Test
    void yenHasNoDecimalsTheOthersHaveTwo() {
        assertEquals(0, Currencies.decimals("JPY"));
        for (String c : new String[] {"USD", "ZWG", "AED", "ZAR", "GBP", "SAR", "CNY", "RUB"}) {
            assertEquals(2, Currencies.decimals(c), c);
        }
    }

    @Test
    void refusesAmountsTheCurrencyCannotHold() {
        assertThrows(ApiException.class, () -> Currencies.requirePrecision(new BigDecimal("10.50"), "JPY"));
        assertThrows(ApiException.class, () -> Currencies.requirePrecision(new BigDecimal("1.001"), "GBP"));
        assertDoesNotThrow(() -> Currencies.requirePrecision(new BigDecimal("10.00"), "JPY"));
        assertDoesNotThrow(() -> Currencies.requirePrecision(new BigDecimal("10.55"), "GBP"));
    }

    @Test
    void writesAmountsTheWayTheCurrencyDoes() {
        assertEquals("1500", Currencies.plain(new BigDecimal("1500.0000"), "JPY"));
        assertEquals("1500.00", Currencies.plain(new BigDecimal("1500"), "CNY"));
    }
}
