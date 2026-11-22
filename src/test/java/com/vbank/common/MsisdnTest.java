package com.vbank.common;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class MsisdnTest {
    @Test
    void acceptsTheUsualWaysPeopleWriteANumber() {
        for (String s : new String[] {"0771234567", "+263 77 123 4567", "263771234567", "771234567", "077-123-4567"}) {
            assertEquals("263771234567", Msisdn.normalize(s).orElseThrow(), s);
        }
        assertEquals("771234567", Msisdn.national("263771234567"));
    }

    @Test
    void refusesWhatIsNotAZimbabweMobile() {
        for (String s : new String[] {"", "abc", "0242123456", "27821234567", "07712345678", "me@example.com"}) {
            assertTrue(Msisdn.normalize(s).isEmpty(), s);
        }
        assertTrue(Msisdn.normalize(null).isEmpty());
    }
}
