package com.vbank.pin;

/** Rejects PINs that are trivial to guess: one repeated digit, or a straight run up or down. */
public final class PinRules {
    private PinRules() {}

    public static boolean isWeak(String pin) {
        boolean same = true;
        boolean up = true;
        boolean down = true;
        for (int i = 1; i < pin.length(); i++) {
            int diff = pin.charAt(i) - pin.charAt(i - 1);
            same &= diff == 0;
            up &= diff == 1;
            down &= diff == -1;
        }
        return same || up || down;
    }
}
