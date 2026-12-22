package com.vbank.account;

import com.vbank.common.ApiException;
import com.vbank.common.Names;
import com.vbank.ledger.LedgerEntry;
import com.vbank.ledger.LedgerEntryRepository;
import com.vbank.ledger.LedgerTransaction;
import com.vbank.ledger.LedgerTransactionRepository;
import com.vbank.rail.PaymentRails;
import com.vbank.transfer.TransferLimits;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {
    private static final int MAX_PAGE_SIZE = 100;

    private final AccountRepository accounts;
    private final AccountService accountService;
    private final UserRepository users;
    private final LedgerEntryRepository entries;
    private final LedgerTransactionRepository transactions;
    private final TransferLimits limits;
    private final PaymentRails rails;

    public AccountController(AccountRepository accounts, AccountService accountService, UserRepository users,
                             LedgerEntryRepository entries, LedgerTransactionRepository transactions,
                             TransferLimits limits, PaymentRails rails) {
        this.accounts = accounts;
        this.accountService = accountService;
        this.users = users;
        this.entries = entries;
        this.transactions = transactions;
        this.limits = limits;
        this.rails = rails;
    }

    public record AccountResponse(String accountNumber, String currency, AccountStatus status, BigDecimal balance) {}

    public record LimitsResponse(BigDecimal perTransferMax, BigDecimal dailyMax, BigDecimal usedToday,
                                 BigDecimal remainingToday) {}

    public record AccountDetailsResponse(String accountNumber, String currency, AccountStatus status,
                                         BigDecimal balance, Instant createdAt, LimitsResponse transferLimits) {}

    public record OpenAccountRequest(@NotBlank @Pattern(regexp = "^[A-Za-z]{3}$", message = "must be a 3-letter currency code") String currency) {}

    public record RecipientResponse(String accountNumber, String currency, String holderName) {}

    /** amount is always positive; direction says which way it went. */
    public record TransactionItem(String reference, String type, String direction, BigDecimal amount,
                                  BigDecimal balanceAfter, String counterpartyName, String counterpartyAccount,
                                  String description, Instant createdAt) {}

    public record TransactionPage(List<TransactionItem> items, int page, int size, boolean hasMore) {}

    @GetMapping
    public List<AccountResponse> list(@AuthenticationPrincipal Long userId) {
        return accounts.findByUserIdOrderByIdAsc(userId).stream().map(AccountController::toResponse).toList();
    }

    /** The first (registration) account. Kept for older clients; use GET /accounts for all of them. */
    @GetMapping("/me")
    public AccountResponse mine(@AuthenticationPrincipal Long userId) {
        Account a = accounts.findFirstByUserIdOrderByIdAsc(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "No account for this user"));
        return toResponse(a);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public AccountResponse open(@AuthenticationPrincipal Long userId, @Valid @RequestBody OpenAccountRequest r) {
        return toResponse(accountService.openAccount(userId, r.currency()));
    }

    /** Confirms who an account number belongs to before sending money. Only a masked name is returned. */
    @GetMapping("/lookup/{accountNumber}")
    public RecipientResponse lookup(@PathVariable String accountNumber) {
        if (!AccountNumbers.isValid(accountNumber)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ACCOUNT_NUMBER", "That account number is not valid");
        }
        Account a = accounts.findByAccountNumber(accountNumber)
                .filter(x -> x.getKind() == AccountKind.CUSTOMER && x.getStatus() == AccountStatus.ACTIVE)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RECIPIENT_NOT_FOUND", "No active account with that number"));
        User holder = users.findById(a.getUserId()).orElseThrow();
        return new RecipientResponse(a.getAccountNumber(), a.getCurrency(), Names.mask(holder.getFullName()));
    }

    @GetMapping("/{accountNumber}")
    public AccountDetailsResponse details(@AuthenticationPrincipal Long userId, @PathVariable String accountNumber) {
        Account a = owned(userId, accountNumber);
        TransferLimits.Usage u = limits.usage(a.getId(), a.getCurrency());
        return new AccountDetailsResponse(a.getAccountNumber(), a.getCurrency(), a.getStatus(), a.getBalance(),
                a.getCreatedAt(), new LimitsResponse(u.perTransferMax(), u.dailyMax(), u.usedToday(), u.remainingToday()));
    }

    /** Newest first. */
    @GetMapping("/{accountNumber}/transactions")
    @Transactional(readOnly = true)
    public TransactionPage history(@AuthenticationPrincipal Long userId, @PathVariable String accountNumber,
                                   @RequestParam(defaultValue = "0") int page,
                                   @RequestParam(defaultValue = "20") int size) {
        Account a = owned(userId, accountNumber);
        int pageSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        int pageNo = Math.max(0, page);
        Slice<LedgerEntry> slice = entries.findByAccountIdOrderByIdDesc(a.getId(), PageRequest.of(pageNo, pageSize));
        List<LedgerEntry> pageRows = slice.getContent();

        Map<Long, LedgerTransaction> txById = transactions.findByIdIn(pageRows.stream().map(LedgerEntry::getTransactionId).toList())
                .stream().collect(Collectors.toMap(LedgerTransaction::getId, Function.identity()));
        List<Long> otherIds = txById.values().stream()
                .map(t -> t.getSourceAccountId().equals(a.getId()) ? t.getDestinationAccountId() : t.getSourceAccountId())
                .distinct().toList();
        Map<Long, Account> otherById = accounts.findByIdIn(otherIds).stream()
                .collect(Collectors.toMap(Account::getId, Function.identity()));
        Map<Long, User> ownerById = users.findAllById(otherById.values().stream()
                        .map(Account::getUserId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(User::getId, Function.identity()));

        List<TransactionItem> items = pageRows.stream().map(e -> {
            LedgerTransaction t = txById.get(e.getTransactionId());
            boolean outgoing = e.getAmount().signum() < 0;
            Account other = otherById.get(outgoing ? t.getDestinationAccountId() : t.getSourceAccountId());
            String name = other.getKind() == AccountKind.SYSTEM
                    ? ("FX".equals(other.getSystemCode()) ? "Currency exchange"
                            : rails.displayName(other.getSystemCode()).orElse("Virtual Bank"))
                    : Names.mask(ownerById.get(other.getUserId()).getFullName());
            String otherNumber = other.getKind() == AccountKind.SYSTEM ? null : Names.maskAccount(other.getAccountNumber());
            return new TransactionItem(t.getReference(), t.getType().name(), outgoing ? "DEBIT" : "CREDIT",
                    e.getAmount().abs(), e.getBalanceAfter(), name, otherNumber, t.getDescription(), t.getCreatedAt());
        }).toList();
        return new TransactionPage(items, pageNo, pageSize, slice.hasNext());
    }

    private Account owned(Long userId, String accountNumber) {
        return accounts.findByAccountNumber(accountNumber)
                .filter(a -> userId.equals(a.getUserId()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "You have no account with that number"));
    }

    private static AccountResponse toResponse(Account a) {
        return new AccountResponse(a.getAccountNumber(), a.getCurrency(), a.getStatus(), a.getBalance());
    }
}
