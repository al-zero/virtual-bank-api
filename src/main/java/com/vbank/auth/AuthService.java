package com.vbank.auth;

import com.vbank.account.AccountService;
import com.vbank.audit.AuditService;
import com.vbank.auth.AuthDtos.*;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.events.EventPublisher;
import com.vbank.notification.NotificationSender;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Service
public class AuthService {
    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final VerificationTokenRepository verificationTokens;
    private final ActivationService activation;
    private final AccountService accounts;
    private final LoginAttemptPolicy policy;
    private final JwtService jwt;
    private final PasswordEncoder encoder;
    private final NotificationSender sender;
    private final AuditService audit;
    private final EventPublisher events;
    private final AppProperties props;
    private final Clock clock;
    private final String dummyHash;

    public AuthService(UserRepository users, RefreshTokenRepository refreshTokens,
                       VerificationTokenRepository verificationTokens, ActivationService activation,
                       AccountService accounts, LoginAttemptPolicy policy, JwtService jwt, PasswordEncoder encoder,
                       NotificationSender sender, AuditService audit, EventPublisher events,
                       AppProperties props, Clock clock) {
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.verificationTokens = verificationTokens;
        this.activation = activation;
        this.accounts = accounts;
        this.policy = policy;
        this.jwt = jwt;
        this.encoder = encoder;
        this.sender = sender;
        this.audit = audit;
        this.events = events;
        this.props = props;
        this.clock = clock;
        this.dummyHash = encoder.encode("not-a-real-password-1");
    }

    // ---------------------------------------------------------------- register

    @Transactional
    public RegisterResponse register(RegisterRequest r) {
        String email = r.email().trim().toLowerCase();
        if (users.existsByEmailIgnoreCase(email)) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "An account with this email already exists");
        }
        if (users.existsByMobile(r.mobile())) {
            throw new ApiException(HttpStatus.CONFLICT, "MOBILE_TAKEN", "An account with this mobile number already exists");
        }
        User u = new User();
        u.setFullName(r.fullName().trim());
        u.setEmail(email);
        u.setMobile(r.mobile());
        u.setPasswordHash(encoder.encode(r.password()));
        u.setStatus(UserStatus.PENDING);
        u.setCreatedAt(clock.instant());
        u = users.save(u);

        accounts.createPendingAccount(u.getId());
        activation.sendEmailActivation(u);
        activation.sendMobileActivation(u);
        audit.record(u.getId(), "REGISTERED", null);
        events.publish("user.registered", String.valueOf(u.getId()), Map.of("userId", u.getId()));
        return new RegisterResponse(u.getId(), u.getStatus().name(),
                "Account created. Check your email and phone to activate it.");
    }

    // ---------------------------------------------------------------- login

    // noRollbackFor: the failed-attempt counter and audit row must be saved even though we throw.
    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse login(LoginRequest r) {
        Instant now = clock.instant();
        User u = users.findByEmailIgnoreCase(r.email().trim()).orElse(null);
        if (u == null) {
            encoder.matches(r.password(), dummyHash); // keep timing similar for unknown emails
            throw invalidCredentials();
        }
        if (policy.isLocked(u, now)) {
            audit.record(u.getId(), "LOGIN_BLOCKED_LOCKED", null);
            throw locked(u, now);
        }
        if (!encoder.matches(r.password(), u.getPasswordHash())) {
            boolean nowLocked = policy.recordFailure(u, now);
            users.save(u);
            audit.record(u.getId(), nowLocked ? "ACCOUNT_LOCKED" : "LOGIN_FAILED", null);
            if (nowLocked) {
                events.publish("security.event", String.valueOf(u.getId()),
                        Map.of("userId", u.getId(), "type", "ACCOUNT_LOCKED"));
                throw locked(u, now);
            }
            throw invalidCredentials();
        }
        if (u.getStatus() == UserStatus.PENDING) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_NOT_ACTIVATED",
                    "Activate your account using the email link and the SMS code first");
        }
        if (u.getStatus() == UserStatus.SUSPENDED) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_SUSPENDED", "This account is suspended");
        }
        policy.recordSuccess(u);
        users.save(u);
        audit.record(u.getId(), "LOGIN_SUCCESS", null);
        return issueTokens(u);
    }

    private ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Email or password is incorrect");
    }

    private ApiException locked(User u, Instant now) {
        long secs = policy.retryAfterSeconds(u, now);
        return new ApiException(HttpStatus.LOCKED, "ACCOUNT_LOCKED",
                "Too many wrong passwords. Try again later or reset your password.",
                Map.of("retryAfterSeconds", secs));
    }

    // ---------------------------------------------------------------- tokens

    private TokenResponse issueTokens(User u) {
        return new TokenResponse(jwt.createAccessToken(u), newRefreshToken(u).raw(), jwt.accessTtlSeconds(), "Bearer");
    }

    private record IssuedRefresh(String raw, RefreshToken entity) {}

    private IssuedRefresh newRefreshToken(User u) {
        Instant now = clock.instant();
        String raw = Tokens.randomToken();
        RefreshToken rt = new RefreshToken();
        rt.setUserId(u.getId());
        rt.setTokenHash(Tokens.sha256(raw));
        rt.setCreatedAt(now);
        rt.setExpiresAt(now.plus(Duration.ofDays(props.jwt().refreshTtlDays())));
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest req = attrs.getRequest();
            rt.setIp(req.getRemoteAddr());
            String ua = req.getHeader("User-Agent");
            rt.setDeviceLabel(ua == null ? null : ua.substring(0, Math.min(ua.length(), 200)));
        }
        return new IssuedRefresh(raw, refreshTokens.save(rt));
    }

    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse refresh(String rawRefresh) {
        Instant now = clock.instant();
        RefreshToken rt = refreshTokens.findByTokenHash(Tokens.sha256(rawRefresh))
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "Sign in again"));
        if (rt.getRevokedAt() != null) {
            // A rotated-out token was presented again: assume theft and end every session for this user.
            revokeAll(rt.getUserId(), now);
            audit.record(rt.getUserId(), "REFRESH_REUSE_DETECTED", null);
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "Sign in again");
        }
        if (!rt.getExpiresAt().isAfter(now)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "Sign in again");
        }
        User u = users.findById(rt.getUserId()).orElseThrow();
        if (u.getStatus() != UserStatus.ACTIVE) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "Sign in again");
        }
        IssuedRefresh next = newRefreshToken(u);
        rt.setRevokedAt(now);
        rt.setReplacedBy(next.entity().getId());
        return new TokenResponse(jwt.createAccessToken(u), next.raw(), jwt.accessTtlSeconds(), "Bearer");
    }

    @Transactional
    public void logout(String rawRefresh) {
        refreshTokens.findByTokenHash(Tokens.sha256(rawRefresh)).ifPresent(rt -> {
            if (rt.getRevokedAt() == null) {
                rt.setRevokedAt(clock.instant());
                audit.record(rt.getUserId(), "LOGOUT", null);
            }
        });
    }

    private void revokeAll(Long userId, Instant now) {
        for (RefreshToken t : refreshTokens.findByUserIdAndRevokedAtIsNull(userId)) {
            t.setRevokedAt(now);
        }
    }

    // ---------------------------------------------------------------- forgot / reset

    /** Always behaves the same whether or not the email exists. */
    @Transactional
    public void forgotPassword(String email) {
        User u = users.findByEmailIgnoreCase(email.trim()).orElse(null);
        if (u == null) {
            return;
        }
        String raw = activation.issue(u.getId(), TokenType.PASSWORD_RESET, Tokens.randomToken(),
                Duration.ofMinutes(props.reset().tokenMinutes()));
        String link = props.publicBaseUrl() + "/reset-password?token=" + raw;
        sender.sendEmail(u.getEmail(), "Reset your password",
                "Use this link to choose a new password: " + link + "\n\nIt works once and expires in "
                        + props.reset().tokenMinutes() + " minutes. If you did not ask for this, ignore this email.");
        audit.record(u.getId(), "PASSWORD_RESET_REQUESTED", null);
        events.publish("password.reset.requested", String.valueOf(u.getId()), Map.of("userId", u.getId()));
    }

    @Transactional
    public void resetPassword(String rawToken, String newPassword) {
        VerificationToken t = activation.consume(rawToken, TokenType.PASSWORD_RESET);
        User u = users.findById(t.getUserId()).orElseThrow();
        Instant now = clock.instant();
        u.setPasswordHash(encoder.encode(newPassword));
        policy.recordSuccess(u); // clears the failed counter and any lock
        users.save(u);
        revokeAll(u.getId(), now);
        audit.record(u.getId(), "PASSWORD_RESET_DONE", null);
        events.publish("security.event", String.valueOf(u.getId()), Map.of("userId", u.getId(), "type", "PASSWORD_RESET"));
    }
}
