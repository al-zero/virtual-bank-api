package com.vbank.common;

import java.util.Optional;

/** Zimbabwe mobile numbers as mobile-money providers want them: 263 followed by 9 digits starting with 7. */
public final class Msisdn {
    private Msisdn() {}

    /** "0771 234 567", "+263 77 123 4567", "771234567" and "263771234567" all become "263771234567". */
    public static Optional<String> normalize(String raw) {
        if (raw == null) return Optional.empty();
        String d = raw.replaceAll("[\\s()+-]", "");
        if (!d.matches("\\d+")) return Optional.empty();
        if (d.startsWith("263")) d = d.substring(3);
        else if (d.startsWith("0")) d = d.substring(1);
        return d.matches("7\\d{8}") ? Optional.of("263" + d) : Optional.empty();
    }

    /** The 9-digit national form, e.g. "771234567", used by some EcoCash APIs. */
    public static String national(String msisdn) {
        return msisdn.startsWith("263") ? msisdn.substring(3) : msisdn;
    }
}
