package com.vbank.audit;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Service
public class AuditService {
    private final AuditEventRepository repo;
    private final Clock clock;

    public AuditService(AuditEventRepository repo, Clock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    /** Runs inside the caller's transaction, so a failed login's audit row survives with its counter update. */
    public void record(Long userId, String type, String details) {
        AuditEvent e = new AuditEvent();
        e.setUserId(userId);
        e.setEventType(type);
        e.setDetails(details);
        e.setCreatedAt(clock.instant());
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest req = attrs.getRequest();
            e.setIp(req.getRemoteAddr());
            String ua = req.getHeader("User-Agent");
            e.setUserAgent(ua == null ? null : ua.substring(0, Math.min(ua.length(), 300)));
        }
        repo.save(e);
    }
}
