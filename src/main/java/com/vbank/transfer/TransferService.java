package com.vbank.transfer;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.account.AccountNumbers;
import com.vbank.account.AccountRepository;
import com.vbank.account.AccountStatus;
import com.vbank.audit.AuditService;
import com.vbank.common.ApiException;
import com.vbank.common.Currencies;
import com.vbank.common.Names;
import com.vbank.events.EventPublisher;
import com.vbank.ledger.LedgerEntry;
import com.vbank.ledger.LedgerEntryRepository;
import com.vbank.ledger.LedgerService;
import com.vbank.ledger.LedgerService.Posting;
import com.vbank.ledger.LedgerTransaction;
import com.vbank.ledger.LedgerTransactionRepository;
import com.vbank.ledger.TransactionType;
import com.vbank.pin.PinService;
import com.vbank.transfer.TransferDtos.TransferRequest;
import com.vbank.transfer.TransferDtos.TransferResponse;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TransferService {
    private static final Logger log = LoggerFactory.getLogger(TransferService.class);
    private static final int MAX_ATTEMPTS = 5;

    private final AccountRepository accounts;
    private final UserRepository users;
    private final LedgerService ledger;
    private final LedgerTransactionRepository transactions;
    private final LedgerEntryRepository entries;
    private final TransferLimits limits;
    private final PinService pins;
    private final AuditService audit;
    private final EventPublisher events;
    private final TransactionTemplate tx;

    public TransferService(AccountRepository accounts, UserRepository users, LedgerService ledger,
                           LedgerTransactionRepository transactions, LedgerEntryRepository entries, TransferLimits limits, PinService pins,
                           AuditService audit, EventPublisher events, TransactionTemplate tx) {
        this.accounts = accounts;
        this.users = users;
        this.ledger = ledger;
        this.transactions = transactions;
        this.entries = entries;
        this.limits = limits;
        this.pins = pins;
        this.audit = audit;
        this.events = events;
        this.tx = tx;
    }

    /**
     * Checks the PIN in its own transaction (so wrong tries are counted), then moves the money in a second one.
     * If another posting changed one of the accounts meanwhile, the version check fails and the whole
     * transfer is retried from fresh balances and limits.
     */
    public TransferResponse transfer(Long userId, TransferRequest r, String idempotencyKey) {
        pins.verify(userId, r.pin());
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(s -> doTransfer(userId, r, idempotencyKey));
            } catch (OptimisticLockingFailureException | PessimisticLockingFailureException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw new ApiException(HttpStatus.CONFLICT, "CONCURRENT_UPDATE",
                            "The account was busy. Check your balance and try again.");
                }
                log.info("Transfer retry {} for user {} after {}", attempt, userId, e.getClass().getSimpleName());
                backOff(attempt);
            } catch (DataIntegrityViolationException e) {
                // Two requests with the same Idempotency-Key raced; the other one won, so return its result.
                TransferResponse previous = idempotencyKey == null ? null
                        : tx.execute(s -> replay(userId, r, idempotencyKey));
                if (previous == null) {
                    throw e;
                }
                return previous;
            }
        }
    }

    /** Random wait that grows with each attempt, so competing transfers stop colliding in lockstep. */
    private static void backOff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(10, 40L * attempt));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "INTERRUPTED", "Try again");
        }
    }

    private TransferResponse doTransfer(Long userId, TransferRequest r, String idempotencyKey) {
        if (idempotencyKey != null) {
            TransferResponse previous = replay(userId, r, idempotencyKey);
            if (previous != null) {
                return previous;
            }
        }
        if (!AccountNumbers.isValid(r.toAccountNumber())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ACCOUNT_NUMBER", "Recipient account number is not valid");
        }
        User sender = users.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Unknown user"));
        if (sender.getStatus() != UserStatus.ACTIVE) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_SUSPENDED", "This profile cannot send money");
        }

        Account from = accounts.findByAccountNumber(r.fromAccountNumber())
                .filter(a -> userId.equals(a.getUserId()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "You have no account with that number"));
        if (from.getStatus() != AccountStatus.ACTIVE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "ACCOUNT_NOT_ACTIVE", "Your account cannot send money right now");
        }
        Account to = accounts.findByAccountNumber(r.toAccountNumber())
                .filter(a -> a.getKind() == AccountKind.CUSTOMER)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RECIPIENT_NOT_FOUND", "No account with that number"));
        if (userId.equals(to.getUserId())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "SELF_TRANSFER", "You cannot send money to your own account");
        }
        if (to.getStatus() != AccountStatus.ACTIVE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RECIPIENT_INACTIVE", "That account cannot receive money right now");
        }
        if (!from.getCurrency().equals(to.getCurrency())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "CURRENCY_MISMATCH",
                    "The recipient account is in " + to.getCurrency() + ". Send from your " + to.getCurrency()
                            + " account; currency conversion is not supported yet.",
                    Map.of("recipientCurrency", to.getCurrency()));
        }

        BigDecimal amount = r.amount();
        Currencies.requirePrecision(amount, from.getCurrency());
        TransferLimits.Usage usage = limits.usage(from.getId(), from.getCurrency());
        if (amount.compareTo(usage.perTransferMax()) > 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "LIMIT_PER_TRANSFER",
                    "The most you can send at once is " + Currencies.plain(usage.perTransferMax(), from.getCurrency()) + " " + from.getCurrency(),
                    Map.of("perTransferMax", usage.perTransferMax()));
        }
        if (usage.usedToday().add(amount).compareTo(usage.dailyMax()) > 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "LIMIT_DAILY",
                    "This would take you over today's limit of " + Currencies.plain(usage.dailyMax(), from.getCurrency()) + " " + from.getCurrency(),
                    Map.of("dailyMax", usage.dailyMax(), "remainingToday", usage.remainingToday()));
        }

        String description = r.description() == null || r.description().isBlank() ? null : r.description().trim();
        LedgerTransaction t = ledger.post(new Posting(TransactionType.TRANSFER, from, to, amount, description,
                userId, idempotencyKey));
        accounts.flush(); // surface a version conflict here, inside the retry loop

        User recipient = users.findById(to.getUserId()).orElseThrow();
        audit.record(userId, "TRANSFER_SENT", t.getReference());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reference", t.getReference());
        payload.put("fromUserId", userId);
        payload.put("toUserId", recipient.getId());
        payload.put("amount", amount);
        payload.put("currency", from.getCurrency());
        events.publish("transfer.completed", t.getReference(), payload);
        return response(t, from, to, recipient, from.getBalance());
    }

    /** The earlier result for this Idempotency-Key, or null if the key is new. A key reused for a different transfer is refused. */
    private TransferResponse replay(Long userId, TransferRequest r, String idempotencyKey) {
        LedgerTransaction t = transactions.findByInitiatedByAndIdempotencyKey(userId, idempotencyKey).orElse(null);
        if (t == null) {
            return null;
        }
        Account from = accounts.findById(t.getSourceAccountId()).orElseThrow();
        Account to = accounts.findById(t.getDestinationAccountId()).orElseThrow();
        if (!from.getAccountNumber().equals(r.fromAccountNumber()) || !to.getAccountNumber().equals(r.toAccountNumber())
                || t.getAmount().compareTo(r.amount()) != 0) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used for a different transfer");
        }
        BigDecimal balanceAfter = entries.findByTransactionId(t.getId()).stream()
                .filter(e -> e.getAccountId().equals(from.getId()))
                .map(LedgerEntry::getBalanceAfter)
                .findFirst().orElseThrow();
        return response(t, from, to, users.findById(to.getUserId()).orElseThrow(), balanceAfter);
    }

    private TransferResponse response(LedgerTransaction t, Account from, Account to, User recipient,
                                      BigDecimal balanceAfter) {
        return new TransferResponse(t.getReference(), "COMPLETED", t.getCurrency(), t.getAmount(),
                from.getAccountNumber(), to.getAccountNumber(), Names.mask(recipient.getFullName()),
                t.getDescription(), balanceAfter, t.getCreatedAt());
    }
}
