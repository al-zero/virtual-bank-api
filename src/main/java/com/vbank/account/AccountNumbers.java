package com.vbank.account;

import java.security.SecureRandom;

/** 10-digit account numbers: 9 random digits plus a Luhn check digit, so typos are caught early. */
public final class AccountNumbers {
    private static final SecureRandom RANDOM = new SecureRandom();

    private AccountNumbers() {}

    public static String generate() {
        StringBuilder payload = new StringBuilder(9);
        payload.append(1 + RANDOM.nextInt(9)); // no leading zero
        for (int i = 1; i < 9; i++) {
            payload.append(RANDOM.nextInt(10));
        }
        return payload + String.valueOf(checkDigit(payload.toString()));
    }

    static int checkDigit(String payload) {
        int sum = 0;
        for (int i = 0; i < payload.length(); i++) {
            int d = payload.charAt(payload.length() - 1 - i) - '0';
            if (i % 2 == 0) {
                d *= 2;
                if (d > 9) d -= 9;
            }
            sum += d;
        }
        return (10 - sum % 10) % 10;
    }

    public static boolean isValid(String number) {
        if (number == null || !number.matches("\\d{10}")) {
            return false;
        }
        return checkDigit(number.substring(0, 9)) == number.charAt(9) - '0';
    }
}
