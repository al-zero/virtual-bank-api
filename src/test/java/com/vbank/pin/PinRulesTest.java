package com.vbank.pin;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PinRulesTest {
    @Test
    void rejectsRepeatsAndRuns() {
        for (String pin : new String[] {"000000", "777777", "123456", "456789", "654321", "987654"}) {
            assertTrue(PinRules.isWeak(pin), pin);
        }
    }

    @Test
    void acceptsOrdinaryPins() {
        for (String pin : new String[] {"482915", "112233", "123457", "909090"}) {
            assertFalse(PinRules.isWeak(pin), pin);
        }
    }
}
