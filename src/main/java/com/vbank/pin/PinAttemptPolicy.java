package com.vbank.pin;

import com.vbank.user.User;
import java.time.Duration;
import java.time.Instant;

/**
 * Same rules as LoginAttemptPolicy, applied to the transaction PIN's own counter and lock, so a PIN lock
 * never blocks login and a login lock never touches the PIN.
 */
public class PinAttemptPolicy {
    private final int maxAttempts;
    private final Duration lockDuration;

    public PinAttemptPolicy(int maxAttempts, Duration lockDuration) {
        this.maxAttempts = maxAttempts;
        this.lockDuration = lockDuration;
    }

    public boolean isLocked(User user, Instant now) {
        return user.getPinLockedUntil() != null && user.getPinLockedUntil().isAfter(now);
    }

    public long retryAfterSeconds(User user, Instant now) {
        long millis = Duration.between(now, user.getPinLockedUntil()).toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }

    /** Returns true if this failure triggered a lock. */
    public boolean recordFailure(User user, Instant now) {
        if (user.getPinLockedUntil() != null && !user.getPinLockedUntil().isAfter(now)) {
            user.setPinLockedUntil(null);
            user.setPinFailedAttempts(0);
        }
        user.setPinFailedAttempts(user.getPinFailedAttempts() + 1);
        if (user.getPinFailedAttempts() >= maxAttempts) {
            user.setPinLockedUntil(now.plus(lockDuration));
            user.setPinFailedAttempts(0);
            return true;
        }
        return false;
    }

    public void recordSuccess(User user) {
        user.setPinFailedAttempts(0);
        user.setPinLockedUntil(null);
    }

    public int attemptsLeft(User user) {
        return Math.max(0, maxAttempts - user.getPinFailedAttempts());
    }
}
