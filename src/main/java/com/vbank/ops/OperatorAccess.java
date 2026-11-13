package com.vbank.ops;

import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.user.UserRepository;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Who may see operator views. For now a list of sign-in emails in config (app.operators.emails);
 * proper roles come with the admin portal in phase 6.
 */
@Component
public class OperatorAccess {
    private final UserRepository users;
    private final Set<String> emails;

    public OperatorAccess(UserRepository users, AppProperties props) {
        this.users = users;
        List<String> configured = props.operators() == null || props.operators().emails() == null
                ? List.of() : props.operators().emails();
        this.emails = configured.stream().map(e -> e.trim().toLowerCase(Locale.ROOT)).filter(e -> !e.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    public boolean isOperator(Long userId) {
        return userId != null && users.findById(userId)
                .map(u -> emails.contains(u.getEmail().toLowerCase(Locale.ROOT)))
                .orElse(false);
    }

    public void require(Long userId) {
        if (!isOperator(userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OPERATOR_ONLY", "Only bank operators can see this");
        }
    }
}
