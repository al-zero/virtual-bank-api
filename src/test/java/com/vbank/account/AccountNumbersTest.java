package com.vbank.account;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class AccountNumbersTest {

    @Test
    void generatedNumbersAreTenDigitsAndPassLuhn() {
        for (int i = 0; i < 500; i++) {
            String n = AccountNumbers.generate();
            assertEquals(10, n.length());
            assertTrue(AccountNumbers.isValid(n), n);
        }
    }

    @Test
    void knownLuhnValueIsAccepted() {
        // payload 799273987 gives check digit 5 (derived from the Luhn algorithm)
        assertTrue(AccountNumbers.isValid("7992739875"));
    }

    @Test
    void singleDigitTypoIsRejected() {
        assertFalse(AccountNumbers.isValid("7992739871"));
        assertFalse(AccountNumbers.isValid("12345"));
        assertFalse(AccountNumbers.isValid(null));
    }
}
