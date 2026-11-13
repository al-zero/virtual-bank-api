package com.vbank.account;

import com.vbank.common.ApiException;
import com.vbank.config.AppProperties;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {
    private final AccountRepository accounts;
    private final UserRepository users;
    private final AppProperties props;
    private final Clock clock;

    public AccountService(AccountRepository accounts, UserRepository users, AppProperties props, Clock clock) {
        this.accounts = accounts;
        this.users = users;
        this.props = props;
        this.clock = clock;
    }

    /** Creates the virtual account at registration. It stays PENDING until both contacts are verified. */
    public Account createPendingAccount(Long userId) {
        return create(userId, props.accounts().defaultCurrency(), AccountStatus.PENDING);
    }

    /** Opens an extra account in another supported currency for an already active user. */
    @Transactional
    public Account openAccount(Long userId, String currency) {
        String ccy = currency.trim().toUpperCase();
        if (!isSupported(ccy)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_CURRENCY", "Currency " + ccy + " is not supported",
                    Map.of("supported", List.copyOf(props.accounts().currencies().keySet())));
        }
        User u = users.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Unknown user"));
        if (u.getStatus() != UserStatus.ACTIVE) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_NOT_ACTIVATED", "Activate your profile first");
        }
        if (accounts.existsByUserIdAndCurrency(userId, ccy)) {
            throw new ApiException(HttpStatus.CONFLICT, "ACCOUNT_EXISTS", "You already have a " + ccy + " account");
        }
        return create(userId, ccy, AccountStatus.ACTIVE);
    }

    public void activateFor(Long userId) {
        for (Account a : accounts.findByUserIdOrderByIdAsc(userId)) {
            if (a.getStatus() == AccountStatus.PENDING) {
                a.setStatus(AccountStatus.ACTIVE);
                accounts.save(a);
            }
        }
    }

    /** The bank's own account for {@code code} in this currency, created the first time it is needed. */
    public Account systemAccount(String code, String currency) {
        return accounts.findBySystemCodeAndCurrency(code, currency).orElseGet(() -> {
            Account a = new Account();
            a.setAccountNumber(newAccountNumber());
            a.setCurrency(currency);
            a.setKind(AccountKind.SYSTEM);
            a.setSystemCode(code);
            a.setStatus(AccountStatus.ACTIVE);
            a.setCreatedAt(clock.instant());
            return accounts.save(a);
        });
    }

    public boolean isSupported(String currency) {
        return props.accounts().currencies().containsKey(currency);
    }

    private Account create(Long userId, String currency, AccountStatus status) {
        Account a = new Account();
        a.setUserId(userId);
        a.setAccountNumber(newAccountNumber());
        a.setCurrency(currency);
        a.setStatus(status);
        a.setCreatedAt(clock.instant());
        return accounts.save(a);
    }

    private String newAccountNumber() {
        String number;
        do {
            number = AccountNumbers.generate();
        } while (accounts.existsByAccountNumber(number));
        return number;
    }
}
