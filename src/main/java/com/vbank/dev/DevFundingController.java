package com.vbank.dev;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.account.AccountRepository;
import com.vbank.account.AccountService;
import com.vbank.common.ApiException;
import com.vbank.common.Currencies;
import com.vbank.ledger.LedgerService;
import com.vbank.ledger.LedgerService.Posting;
import com.vbank.ledger.LedgerTransaction;
import com.vbank.ledger.TransactionType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * Local-development only (app.dev-tools.enabled=true): credits test money to any customer account, posted
 * through the ledger from the FUNDING system account like any other movement. Replaced by real pay-ins later.
 */
@RestController
@RequestMapping("/api/v1/dev")
@ConditionalOnProperty(name = "app.dev-tools.enabled", havingValue = "true")
public class DevFundingController {
    private final AccountRepository accounts;
    private final AccountService accountService;
    private final LedgerService ledger;

    public DevFundingController(AccountRepository accounts, AccountService accountService, LedgerService ledger) {
        this.accounts = accounts;
        this.accountService = accountService;
        this.ledger = ledger;
    }

    public record FundRequest(@NotBlank String accountNumber,
                              @NotNull @DecimalMin("0.01") @Digits(integer = 15, fraction = 2) BigDecimal amount) {}

    public record FundResponse(String reference, String accountNumber, BigDecimal balance) {}

    @PostMapping("/fund")
    @Transactional
    public FundResponse fund(@AuthenticationPrincipal Long userId, @Valid @RequestBody FundRequest r) {
        Account target = accounts.findByAccountNumber(r.accountNumber())
                .filter(a -> a.getKind() == AccountKind.CUSTOMER)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "No account with that number"));
        Currencies.requirePrecision(r.amount(), target.getCurrency());
        Account funding = accountService.systemAccount("FUNDING", target.getCurrency());
        LedgerTransaction t = ledger.post(new Posting(TransactionType.FUNDING, funding, target, r.amount(),
                "Test funding", userId, null));
        return new FundResponse(t.getReference(), target.getAccountNumber(), target.getBalance());
    }
}
