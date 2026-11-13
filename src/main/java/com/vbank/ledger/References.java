package com.vbank.ledger;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Customer-facing transaction references such as VB261030K7Q2MX4R: date plus 8 random characters. */
final class References {
    // No 0/O or 1/I/L, so a reference read out over the phone is not misheard.
    private static final char[] ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ".toCharArray();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyMMdd").withZone(ZoneOffset.UTC);
    private static final SecureRandom RANDOM = new SecureRandom();

    private References() {}

    static String generate(Instant now) {
        StringBuilder sb = new StringBuilder("VB").append(DATE.format(now));
        for (int i = 0; i < 8; i++) {
            sb.append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]);
        }
        return sb.toString();
    }
}
