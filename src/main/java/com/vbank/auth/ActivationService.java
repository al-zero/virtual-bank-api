package com.vbank.auth;

import com.vbank.account.AccountService;
import com.vbank.audit.AuditService;
import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.events.EventPublisher;
import com.vbank.notification.NotificationSender;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ActivationService {
    private final VerificationTokenRepository tokens;
    private final UserRepository users;
    private final AccountService accounts;
    private final NotificationSender sender;
    private final AuditService audit;
    private final EventPublisher events;
    private final AppProperties props;
    private final Clock clock;

    public ActivationService(VerificationTokenRepository tokens, UserRepository users, AccountService accounts,
                             NotificationSender sender, AuditService audit, EventPublisher events,
                             AppProperties props, Clock clock) {
        this.tokens = tokens;
        this.users = users;
        this.accounts = accounts;
        this.sender = sender;
        this.audit = audit;
        this.events = events;
        this.props = props;
        this.clock = clock;
    }

    /** Creates a token, replacing any earlier unused token of the same type. Returns the raw value to send. */
    String issue(Long userId, TokenType type, String rawValue, Duration ttl) {
        Instant now = clock.instant();
        for (VerificationToken old : tokens.findByUserIdAndTypeAndUsedAtIsNull(userId, type)) {
            old.setUsedAt(now);
        }
        VerificationToken t = new VerificationToken();
        t.setUserId(userId);
        t.setType(type);
        t.setTokenHash(type == TokenType.SMS_CODE ? Tokens.codeHash(userId, rawValue) : Tokens.sha256(rawValue));
        t.setCreatedAt(now);
        t.setExpiresAt(now.plus(ttl));
        tokens.save(t);
        return rawValue;
    }

    public void sendEmailActivation(User user) {
        String raw = issue(user.getId(), TokenType.EMAIL_ACTIVATION, Tokens.randomToken(),
                Duration.ofHours(props.activation().emailTokenHours()));
        String link = props.publicBaseUrl() + "/api/v1/auth/verify-email?token=" + raw;
        sender.sendEmail(user.getEmail(), "Activate your account",
                "Hi " + user.getFullName() + ",\n\nConfirm your email: " + link
                        + "\n\nThis link works once and expires in " + props.activation().emailTokenHours() + " hours.");
    }

    public void sendMobileActivation(User user) {
        String link = issue(user.getId(), TokenType.SMS_LINK, Tokens.randomToken(),
                Duration.ofMinutes(props.activation().smsCodeMinutes()));
        String code = issue(user.getId(), TokenType.SMS_CODE, Tokens.sixDigitCode(),
                Duration.ofMinutes(props.activation().smsCodeMinutes()));
        sender.sendSms(user.getMobile(), "Your code is " + code + ". Or open "
                + props.publicBaseUrl() + "/api/v1/auth/verify-mobile?token=" + link
                + " (valid " + props.activation().smsCodeMinutes() + " min)");
    }

    @Transactional
    public void verifyEmail(String rawToken) {
        VerificationToken t = consume(rawToken, TokenType.EMAIL_ACTIVATION);
        User u = users.findById(t.getUserId()).orElseThrow();
        u.setEmailVerifiedAt(clock.instant());
        afterVerified(u, "EMAIL_VERIFIED");
    }

    @Transactional
    public void verifyMobileLink(String rawToken) {
        VerificationToken t = consume(rawToken, TokenType.SMS_LINK);
        completeMobile(t.getUserId());
    }

    @Transactional(noRollbackFor = ApiException.class)
    public void verifyMobileCode(String email, String code) {
        User u = users.findByEmailIgnoreCase(email).orElseThrow(this::invalidToken);
        List<VerificationToken> open = tokens.findByUserIdAndTypeAndUsedAtIsNull(u.getId(), TokenType.SMS_CODE);
        Instant now = clock.instant();
        VerificationToken current = open.stream().filter(t -> t.getExpiresAt().isAfter(now)).findFirst()
                .orElseThrow(this::invalidToken);
        if (!current.getTokenHash().equals(Tokens.codeHash(u.getId(), code))) {
            current.setAttempts(current.getAttempts() + 1);
            if (current.getAttempts() >= props.activation().maxCodeAttempts()) {
                current.setUsedAt(now); // too many guesses: the code is dead, user must request a new one
            }
            audit.record(u.getId(), "MOBILE_CODE_WRONG", null);
            throw invalidToken();
        }
        current.setUsedAt(now);
        completeMobile(u.getId());
    }

    private void completeMobile(Long userId) {
        User u = users.findById(userId).orElseThrow();
        u.setMobileVerifiedAt(clock.instant());
        for (VerificationToken left : tokens.findByUserIdAndTypeAndUsedAtIsNull(userId, TokenType.SMS_LINK)) {
            left.setUsedAt(clock.instant());
        }
        for (VerificationToken left : tokens.findByUserIdAndTypeAndUsedAtIsNull(userId, TokenType.SMS_CODE)) {
            left.setUsedAt(clock.instant());
        }
        afterVerified(u, "MOBILE_VERIFIED");
    }

    private void afterVerified(User u, String auditType) {
        audit.record(u.getId(), auditType, null);
        if (u.getEmailVerifiedAt() != null && u.getMobileVerifiedAt() != null && u.getStatus() == UserStatus.PENDING) {
            u.setStatus(UserStatus.ACTIVE);
            accounts.activateFor(u.getId());
            audit.record(u.getId(), "ACCOUNT_ACTIVATED", null);
            events.publish("user.activated", String.valueOf(u.getId()), Map.of("userId", u.getId()));
        }
        users.save(u);
    }

    @Transactional
    public void resend(String email, String channel) {
        User u = users.findByEmailIgnoreCase(email).orElse(null);
        if (u == null) {
            return; // same response as success, so the endpoint does not reveal who is registered
        }
        List<TokenType> types = channel.equals("EMAIL")
                ? List.of(TokenType.EMAIL_ACTIVATION) : List.of(TokenType.SMS_CODE);
        long sentLastHour = tokens.countByUserIdAndTypeInAndCreatedAtAfter(u.getId(), types,
                clock.instant().minus(Duration.ofHours(1)));
        // The first message at registration counts, hence +1.
        if (sentLastHour >= props.activation().resendPerHour() + 1L) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RESEND_LIMIT",
                    "Too many activation messages requested. Try again later.");
        }
        if (channel.equals("EMAIL") && u.getEmailVerifiedAt() == null) {
            sendEmailActivation(u);
        } else if (channel.equals("MOBILE") && u.getMobileVerifiedAt() == null) {
            sendMobileActivation(u);
        }
        audit.record(u.getId(), "ACTIVATION_RESENT", channel);
    }

    VerificationToken consume(String rawToken, TokenType type) {
        VerificationToken t = tokens.findByTokenHashAndType(Tokens.sha256(rawToken), type)
                .orElseThrow(this::invalidToken);
        Instant now = clock.instant();
        if (t.getUsedAt() != null || !t.getExpiresAt().isAfter(now)) {
            throw invalidToken();
        }
        t.setUsedAt(now);
        return t;
    }

    ApiException invalidToken() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_OR_EXPIRED_TOKEN", "This link or code is invalid or has expired");
    }
}
