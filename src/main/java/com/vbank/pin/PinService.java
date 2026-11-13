package com.vbank.pin;

import com.vbank.audit.AuditService;
import com.vbank.auth.LoginAttemptPolicy;
import com.vbank.common.ApiException;
import com.vbank.events.EventPublisher;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PinService {
    private final UserRepository users;
    private final PinAttemptPolicy pinPolicy;
    private final LoginAttemptPolicy loginPolicy;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    private final EventPublisher events;
    private final Clock clock;

    public PinService(UserRepository users, PinAttemptPolicy pinPolicy, LoginAttemptPolicy loginPolicy,
                      PasswordEncoder encoder, AuditService audit, EventPublisher events, Clock clock) {
        this.users = users;
        this.pinPolicy = pinPolicy;
        this.loginPolicy = loginPolicy;
        this.encoder = encoder;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
    }

    /**
     * Sets or changes the PIN. The login password is required, and wrong passwords here count towards the
     * login lock. A successful change also clears a PIN lock, which is how a locked-out user recovers.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public void setPin(Long userId, String password, String pin) {
        if (PinRules.isWeak(pin)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEAK_PIN", "Choose a PIN that is not one repeated digit or a sequence");
        }
        Instant now = clock.instant();
        User u = load(userId);
        if (loginPolicy.isLocked(u, now)) {
            throw new ApiException(HttpStatus.LOCKED, "ACCOUNT_LOCKED", "Too many wrong passwords. Try again later.",
                    Map.of("retryAfterSeconds", loginPolicy.retryAfterSeconds(u, now)));
        }
        if (!encoder.matches(password, u.getPasswordHash())) {
            boolean nowLocked = loginPolicy.recordFailure(u, now);
            users.save(u);
            audit.record(u.getId(), nowLocked ? "ACCOUNT_LOCKED" : "PIN_SET_BAD_PASSWORD", null);
            if (nowLocked) {
                throw new ApiException(HttpStatus.LOCKED, "ACCOUNT_LOCKED", "Too many wrong passwords. Try again later.",
                        Map.of("retryAfterSeconds", loginPolicy.retryAfterSeconds(u, now)));
            }
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PASSWORD", "Password is incorrect");
        }
        boolean change = u.getPinHash() != null;
        u.setPinHash(encoder.encode(pin));
        pinPolicy.recordSuccess(u);
        loginPolicy.recordSuccess(u);
        users.save(u);
        audit.record(u.getId(), change ? "PIN_CHANGED" : "PIN_SET", null);
        events.publish("security.event", String.valueOf(u.getId()),
                Map.of("userId", u.getId(), "type", change ? "PIN_CHANGED" : "PIN_SET"));
    }

    /**
     * Throws unless the PIN is right. Runs in its own transaction so a wrong attempt is counted even though
     * the transfer that asked for it never starts.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public void verify(Long userId, String pin) {
        Instant now = clock.instant();
        User u = load(userId);
        if (u.getPinHash() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "PIN_NOT_SET", "Set a transaction PIN first");
        }
        if (pinPolicy.isLocked(u, now)) {
            throw pinLocked(u, now);
        }
        if (!encoder.matches(pin, u.getPinHash())) {
            boolean nowLocked = pinPolicy.recordFailure(u, now);
            users.save(u);
            audit.record(u.getId(), nowLocked ? "PIN_LOCKED" : "PIN_FAILED", null);
            if (nowLocked) {
                events.publish("security.event", String.valueOf(u.getId()), Map.of("userId", u.getId(), "type", "PIN_LOCKED"));
                throw pinLocked(u, now);
            }
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_PIN", "Transaction PIN is incorrect",
                    Map.of("attemptsLeft", pinPolicy.attemptsLeft(u)));
        }
        if (u.getPinFailedAttempts() > 0) {
            pinPolicy.recordSuccess(u);
            users.save(u);
        }
    }

    private User load(Long userId) {
        return users.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Unknown user"));
    }

    private ApiException pinLocked(User u, Instant now) {
        return new ApiException(HttpStatus.LOCKED, "PIN_LOCKED",
                "Too many wrong PINs. Try again later or set a new PIN with your password.",
                Map.of("retryAfterSeconds", pinPolicy.retryAfterSeconds(u, now)));
    }
}
