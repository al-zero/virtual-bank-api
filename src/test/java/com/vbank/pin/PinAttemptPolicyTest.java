package com.vbank.pin;

import static org.junit.jupiter.api.Assertions.*;

import com.vbank.user.User;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class PinAttemptPolicyTest {
    private final PinAttemptPolicy policy = new PinAttemptPolicy(3, Duration.ofMinutes(30));
    private final Instant t0 = Instant.parse("2026-10-30T10:00:00Z");

    @Test
    void thirdWrongPinLocks() {
        User u = new User();
        assertFalse(policy.recordFailure(u, t0));
        assertEquals(2, policy.attemptsLeft(u));
        assertFalse(policy.recordFailure(u, t0));
        assertEquals(1, policy.attemptsLeft(u));
        assertTrue(policy.recordFailure(u, t0));
        assertTrue(policy.isLocked(u, t0.plusSeconds(1)));
        assertEquals(1800, policy.retryAfterSeconds(u, t0));
    }

    @Test
    void pinLockLeavesLoginCounterAlone() {
        User u = new User();
        u.setFailedAttempts(2);
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        assertEquals(2, u.getFailedAttempts());
        assertNull(u.getLockedUntil());
    }

    @Test
    void lockExpiresAndCounterRestarts() {
        User u = new User();
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        Instant after = t0.plus(Duration.ofMinutes(30)).plusSeconds(1);
        assertFalse(policy.isLocked(u, after));
        assertFalse(policy.recordFailure(u, after));
        assertEquals(1, u.getPinFailedAttempts());
    }

    @Test
    void successClearsCounter() {
        User u = new User();
        policy.recordFailure(u, t0);
        policy.recordSuccess(u);
        assertEquals(3, policy.attemptsLeft(u));
    }
}
