package com.vbank.user;

import com.vbank.ops.OperatorAccess;
import com.vbank.audit.AuditEvent;
import com.vbank.audit.AuditEventRepository;
import com.vbank.common.ApiException;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/me")
public class MeController {
    private final UserRepository users;
    private final AuditEventRepository audit;

    private final OperatorAccess operators;

    public MeController(UserRepository users, AuditEventRepository audit, OperatorAccess operators) {
        this.users = users;
        this.audit = audit;
        this.operators = operators;
    }

    public record ProfileResponse(Long id, String fullName, String email, String mobile, UserStatus status,
                                  String tier, boolean emailVerified, boolean mobileVerified, boolean pinSet,
                                  boolean operator) {}

    public record SecurityEventResponse(String type, String ip, String details, Instant at) {}

    @GetMapping
    public ProfileResponse me(@AuthenticationPrincipal Long userId) {
        User u = users.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Unknown user"));
        return new ProfileResponse(u.getId(), u.getFullName(), u.getEmail(), u.getMobile(), u.getStatus(),
                u.getTier(), u.getEmailVerifiedAt() != null, u.getMobileVerifiedAt() != null, u.getPinHash() != null,
                operators.isOperator(u.getId()));
    }

    @GetMapping("/security-events")
    public List<SecurityEventResponse> securityEvents(@AuthenticationPrincipal Long userId) {
        return audit.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, 50)).stream()
                .map((AuditEvent e) -> new SecurityEventResponse(e.getEventType(), e.getIp(), e.getDetails(), e.getCreatedAt()))
                .toList();
    }
}
