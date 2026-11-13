package com.vbank.rail;

import java.util.Locale;

/** Which app started a top-up, so the user can be sent back to it after paying. */
public enum TopUpClient {
    WEB, MOBILE;

    /** Null (no redirect, just a small page) for an unknown or missing value. */
    public static TopUpClient parse(String s) {
        if (s == null) return null;
        try {
            return valueOf(s.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public String path() {
        return name().toLowerCase(Locale.ROOT);
    }
}
