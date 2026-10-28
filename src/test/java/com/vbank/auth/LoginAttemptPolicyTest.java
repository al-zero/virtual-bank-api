package com.vbank.auth;

import static org.junit.jupiter.api.Assertions.*;

import com.vbank.user.User;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class LoginAttemptPolicyTest {
    private final LoginAttemptPolicy policy = new LoginAttemptPolicy(3, Duration.ofMinutes(15));
    private final Instant t0 = Instant.parse("2026-10-28T10:00:00Z");

    @Test
    void thirdWrongPasswordLocksForFifteenMinutes() {
        User u = new User();
        assertFalse(policy.recordFailure(u, t0));
        assertFalse(policy.recordFailure(u, t0.plusSeconds(5)));
        assertTrue(policy.recordFailure(u, t0.plusSeconds(10)));

        assertTrue(policy.isLocked(u, t0.plusSeconds(11)));
        assertEquals(Duration.ofMinutes(15), Duration.between(t0.plusSeconds(10), u.getLockedUntil()));
    }

    @Test
    void lockEndsAfterFifteenMinutesAndCounterRestarts() {
        User u = new User();
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        Instant justBefore = t0.plus(Duration.ofMinutes(15)).minusSeconds(1);
        Instant justAfter = t0.plus(Duration.ofMinutes(15)).plusSeconds(1);

        assertTrue(policy.isLocked(u, justBefore));
        assertFalse(policy.isLocked(u, justAfter));

        // first failure after the lock starts a fresh count rather than re-locking at once
        assertFalse(policy.recordFailure(u, justAfter));
        assertEquals(1, u.getFailedAttempts());
        assertNull(u.getLockedUntil());
    }

    @Test
    void successClearsCounterAndLock() {
        User u = new User();
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        policy.recordSuccess(u);
        assertEquals(0, u.getFailedAttempts());
        assertFalse(policy.recordFailure(u, t0));
        assertEquals(1, u.getFailedAttempts());
    }

    @Test
    void retryAfterRoundsUpToWholeSeconds() {
        User u = new User();
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        policy.recordFailure(u, t0);
        assertEquals(900, policy.retryAfterSeconds(u, t0));
        assertEquals(1, policy.retryAfterSeconds(u, t0.plus(Duration.ofMinutes(15)).minusMillis(10)));
    }
}
