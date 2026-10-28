package com.vbank.account;

import java.time.Clock;
import org.springframework.stereotype.Service;

@Service
public class AccountService {
    private static final String DEFAULT_CURRENCY = "USD";
    private final AccountRepository accounts;
    private final Clock clock;

    public AccountService(AccountRepository accounts, Clock clock) {
        this.accounts = accounts;
        this.clock = clock;
    }

    /** Creates the virtual account at registration. It stays PENDING until both contacts are verified. */
    public Account createPendingAccount(Long userId) {
        String number;
        do {
            number = AccountNumbers.generate();
        } while (accounts.existsByAccountNumber(number));
        Account a = new Account();
        a.setUserId(userId);
        a.setAccountNumber(number);
        a.setCurrency(DEFAULT_CURRENCY);
        a.setStatus(AccountStatus.PENDING);
        a.setCreatedAt(clock.instant());
        return accounts.save(a);
    }

    public void activateFor(Long userId) {
        accounts.findFirstByUserIdOrderByIdAsc(userId).ifPresent(a -> {
            a.setStatus(AccountStatus.ACTIVE);
            accounts.save(a);
        });
    }
}
