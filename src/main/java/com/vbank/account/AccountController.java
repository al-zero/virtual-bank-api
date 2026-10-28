package com.vbank.account;

import com.vbank.common.ApiException;
import java.math.BigDecimal;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {
    private final AccountRepository accounts;

    public AccountController(AccountRepository accounts) {
        this.accounts = accounts;
    }

    public record AccountResponse(String accountNumber, String currency, AccountStatus status, BigDecimal balance) {}

    @GetMapping("/me")
    public AccountResponse mine(@AuthenticationPrincipal Long userId) {
        Account a = accounts.findFirstByUserIdOrderByIdAsc(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "No account for this user"));
        return new AccountResponse(a.getAccountNumber(), a.getCurrency(), a.getStatus(), a.getBalance());
    }
}
