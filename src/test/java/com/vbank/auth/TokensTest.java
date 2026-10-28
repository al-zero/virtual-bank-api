package com.vbank.auth;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class TokensTest {

    @Test
    void randomTokensAreUniqueAndLongEnough() {
        assertNotEquals(Tokens.randomToken(), Tokens.randomToken());
        assertTrue(Tokens.randomToken().length() >= 43);
    }

    @Test
    void sixDigitCodeAlwaysHasSixDigits() {
        for (int i = 0; i < 1000; i++) {
            assertTrue(Tokens.sixDigitCode().matches("\\d{6}"));
        }
    }

    @Test
    void sha256IsStableAndCodeHashDependsOnUser() {
        assertEquals(Tokens.sha256("abc"), Tokens.sha256("abc"));
        assertEquals(64, Tokens.sha256("abc").length());
        assertNotEquals(Tokens.codeHash(1L, "123456"), Tokens.codeHash(2L, "123456"));
    }
}
