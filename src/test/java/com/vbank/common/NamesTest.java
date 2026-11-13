package com.vbank.common;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class NamesTest {
    @Test
    void masksSurname() {
        assertEquals("Alpha S.", Names.mask("Alpha Sabawu"));
        assertEquals("Alpha S.", Names.mask("  Alpha  Tendai   Sabawu "));
        assertEquals("Alpha", Names.mask("Alpha"));
    }

    @Test
    void masksAccountNumber() {
        assertEquals("******7890", Names.maskAccount("1234567890"));
    }
}
