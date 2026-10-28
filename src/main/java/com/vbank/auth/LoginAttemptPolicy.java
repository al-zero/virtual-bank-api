package com.vbank.auth;

import com.vbank.user.User;
import java.time.Duration;
import java.time.Instant;

/**
 * Pure lockout rules, kept free of Spring and the database so they can be unit tested with fixed instants.
 * N wrong passwords in a row lock the user for a fixed time; the counter restarts after a lock ends.
 */
public class LoginAttemptPolicy {
    private final int maxAttempts;
    private final Duration lockDuration;

    public LoginAttemptPolicy(int maxAttempts, Duration lockDuration) {
        this.maxAttempts = maxAttempts;
        this.lockDuration = lockDuration;
    }

    public boolean isLocked(User user, Instant now) {
        return user.getLockedUntil() != null && user.getLockedUntil().isAfter(now);
    }

    public long retryAfterSeconds(User user, Instant now) {
        long millis = Duration.between(now, user.getLockedUntil()).toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }

    /** Returns true if this failure triggered a lock. */
    public boolean recordFailure(User user, Instant now) {
        if (user.getLockedUntil() != null && !user.getLockedUntil().isAfter(now)) {
            user.setLockedUntil(null);
            user.setFailedAttempts(0);
        }
        user.setFailedAttempts(user.getFailedAttempts() + 1);
        if (user.getFailedAttempts() >= maxAttempts) {
            user.setLockedUntil(now.plus(lockDuration));
            user.setFailedAttempts(0);
            return true;
        }
        return false;
    }

    public void recordSuccess(User user) {
        user.setFailedAttempts(0);
        user.setLockedUntil(null);
    }

    public int attemptsLeft(User user) {
        return Math.max(0, maxAttempts - user.getFailedAttempts());
    }
}
