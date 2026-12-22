package com.vbank.rail;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.account.AccountRepository;
import com.vbank.account.AccountService;
import com.vbank.account.AccountStatus;
import com.vbank.audit.AuditService;
import com.vbank.common.ApiException;
import com.vbank.common.Currencies;
import com.vbank.events.EventPublisher;
import com.vbank.ledger.LedgerService;
import com.vbank.ledger.LedgerService.Posting;
import com.vbank.ledger.LedgerTransaction;
import com.vbank.ledger.LedgerTransactionRepository;
import com.vbank.ledger.TransactionType;
import com.vbank.pin.PinService;
import com.vbank.rail.PaymentRailAdapter.Money;
import com.vbank.rail.PaymentRailAdapter.PayoutDestination;
import com.vbank.rail.PaymentRailAdapter.PayoutResult;
import com.vbank.transfer.TransferLimits;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Withdrawals (payouts) through a payment rail. Money is never sent before it is held:
 * <ol>
 *   <li>PAYOUT: the amount moves from the customer to PAYOUT_HOLD, in one transaction with the CREATED row.</li>
 *   <li>The rail is asked to pay, outside any transaction, with the row's id as its idempotency key.</li>
 *   <li>PAYOUT_SENT (hold to the rail's account) once the rail says it paid, or PAYOUT_RETURNED (hold back to the
 *       customer) once it says it never will. An unclear answer (timeout, 5xx) changes nothing: the money stays
 *       held and {@link #refresh} or the sweep asks again with the same id, so it is never paid twice or refunded
 *       while it might still arrive.</li>
 * </ol>
 */
@Service
public class WithdrawalService {
    private static final Logger log = LoggerFactory.getLogger(WithdrawalService.class);
    private static final int MAX_ATTEMPTS = 5;
    static final String HOLD = "PAYOUT_HOLD";
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final RailTransferRepository transfers;
    private final AccountRepository accounts;
    private final AccountService accountService;
    private final UserRepository users;
    private final LedgerService ledger;
    private final LedgerTransactionRepository ledgerTransactions;
    private final PaymentRails rails;
    private final TransferLimits limits;
    private final PinService pins;
    private final AuditService audit;
    private final EventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;

    public WithdrawalService(RailTransferRepository transfers, AccountRepository accounts, AccountService accountService,
                             UserRepository users, LedgerService ledger, LedgerTransactionRepository ledgerTransactions,
                             PaymentRails rails, TransferLimits limits, PinService pins, AuditService audit,
                             EventPublisher events, TransactionTemplate tx, Clock clock) {
        this.transfers = transfers;
        this.accounts = accounts;
        this.accountService = accountService;
        this.users = users;
        this.ledger = ledger;
        this.ledgerTransactions = ledgerTransactions;
        this.rails = rails;
        this.limits = limits;
        this.pins = pins;
        this.audit = audit;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    public record StartWithdrawal(String accountNumber, BigDecimal amount, String rail, String destination, String pin) {}

    public record WithdrawalView(String id, String rail, String railName, boolean simulated, RailTransferStatus status,
                                 BigDecimal amount, String currency, String accountNumber, String destination,
                                 String providerStatus, String reference, String failureReason, Instant createdAt) {}

    // ------------------------------------------------------------------ start

    public WithdrawalView start(Long userId, StartWithdrawal r, String idempotencyKey) {
        // The PIN is checked in its own transaction, so wrong tries count even when nothing else happens.
        pins.verify(userId, r.pin());
        if (idempotencyKey != null) {
            Optional<RailTransfer> previous = transfers.findByUserIdAndIdempotencyKey(userId, idempotencyKey);
            if (previous.isPresent()) {
                return view(replay(previous.get(), r));
            }
        }
        User user = users.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Unknown user"));
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_SUSPENDED", "This profile cannot withdraw money");
        }
        Account account = ownedActive(userId, r.accountNumber());
        PaymentRailAdapter rail = rails.forPayOut(r.rail(), account.getCurrency());
        String destination = destination(rail, r.destination());
        BigDecimal amount = r.amount().setScale(2, RoundingMode.UNNECESSARY);
        checkLimits(account, amount);

        RailTransfer held;
        try {
            held = hold(userId, account.getId(), rail, amount, destination, idempotencyKey,
                    "Withdrawal to " + rail.displayName(), null);
        } catch (DataIntegrityViolationException e) {
            // Two requests with the same Idempotency-Key raced; the other one holds the money.
            RailTransfer other = idempotencyKey == null ? null
                    : transfers.findByUserIdAndIdempotencyKey(userId, idempotencyKey).orElse(null);
            if (other == null) {
                throw e;
            }
            return view(replay(other, r));
        }
        audit.record(userId, "WITHDRAWAL_STARTED", held.getPublicId());
        return view(send(held));
    }

    private void checkLimits(Account account, BigDecimal amount) {
        Currencies.requirePrecision(amount, account.getCurrency());
        TransferLimits.Usage usage = limits.usage(account.getId(), account.getCurrency());
        if (amount.compareTo(usage.perTransferMax()) > 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "LIMIT_PER_TRANSFER",
                    "The most you can withdraw at once is " + Currencies.plain(usage.perTransferMax(), account.getCurrency()) + " " + account.getCurrency(),
                    Map.of("perTransferMax", usage.perTransferMax()));
        }
        if (usage.usedToday().add(amount).compareTo(usage.dailyMax()) > 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "LIMIT_DAILY",
                    "This would take you over today's limit of " + Currencies.plain(usage.dailyMax(), account.getCurrency()) + " " + account.getCurrency(),
                    Map.of("dailyMax", usage.dailyMax(), "remainingToday", usage.remainingToday()));
        }
    }

    /**
     * Moves the money from the customer to PAYOUT_HOLD and creates the CREATED row, in one transaction. For a
     * move's onward leg, {@code topUpId} is the top-up it continues, which is linked to it in the same transaction.
     */
    private RailTransfer hold(Long userId, Long accountId, PaymentRailAdapter rail, BigDecimal amount, String destination,
                              String idempotencyKey, String description, Long topUpId) {
        return retrying(() -> tx.execute(s -> {
            Instant now = clock.instant();
            Account from = accounts.findById(accountId).orElseThrow();
            Account hold = accountService.systemAccount(HOLD, from.getCurrency());
            LedgerTransaction posted = ledger.post(new Posting(TransactionType.PAYOUT, from, hold, amount,
                    description, userId, null));
            RailTransfer t = new RailTransfer();
            t.setPublicId(UUID.randomUUID().toString());
            t.setUserId(userId);
            t.setAccountId(from.getId());
            t.setRail(rail.code());
            t.setDirection(RailDirection.OUT);
            t.setAmount(amount);
            t.setCurrency(from.getCurrency());
            t.setStatus(RailTransferStatus.CREATED);
            t.setIdempotencyKey(idempotencyKey);
            t.setDestination(destination);
            t.setLedgerTransactionId(posted.getId());
            t.setCreatedAt(now);
            t.setUpdatedAt(now);
            RailTransfer saved = transfers.saveAndFlush(t);
            if (topUpId != null) {
                RailTransfer topUp = transfers.findById(topUpId).orElseThrow();
                topUp.setOnwardTransferId(saved.getId());
                topUp.setUpdatedAt(now);
                transfers.save(topUp);
            }
            return saved;
        }));
    }

    // ------------------------------------------------------------------ moves (onward legs)

    /**
     * Checks a move's onward leg before any money moves: the rail can pay out this currency, the destination is
     * valid, and the amount is within the withdrawal limits. Returns the destination in the rail's format.
     */
    public String checkOnward(Account account, String railCode, String destination, BigDecimal amount) {
        PaymentRailAdapter rail = rails.forPayOut(railCode, account.getCurrency());
        String d = destination(rail, destination);
        checkLimits(account, amount.setScale(2, RoundingMode.UNNECESSARY));
        return d;
    }

    /**
     * Starts the onward leg of a move whose money has just arrived. The customer confirmed with their PIN when
     * the move started. Keyed by the top-up, so however many paths report the arrival, it starts once.
     * Throws an ApiException when it cannot start (limits, balance, rail off); the money then stays put.
     */
    RailTransfer startOnward(RailTransfer topUp) {
        PaymentRailAdapter rail = rails.forPayOut(topUp.getOnwardRail(), topUp.getCurrency());
        Account account = accounts.findById(topUp.getAccountId()).orElseThrow();
        BigDecimal amount = topUp.getAmount().setScale(2, RoundingMode.HALF_UP);
        String key = "move-" + topUp.getPublicId();
        Optional<RailTransfer> existing = transfers.findByUserIdAndIdempotencyKey(topUp.getUserId(), key);
        if (existing.isPresent()) {
            return existing.get();
        }
        checkLimits(account, amount);
        RailTransfer held;
        try {
            held = hold(topUp.getUserId(), account.getId(), rail, amount, topUp.getOnwardDestination(), key,
                    "Sent on to " + rail.displayName(), topUp.getId());
        } catch (DataIntegrityViolationException e) {
            return transfers.findByUserIdAndIdempotencyKey(topUp.getUserId(), key).orElseThrow(() -> e);
        }
        audit.record(topUp.getUserId(), "MOVE_ONWARD_STARTED", held.getPublicId());
        return send(held);
    }

    private RailTransfer replay(RailTransfer t, StartWithdrawal r) {
        Account a = accounts.findById(t.getAccountId()).orElseThrow();
        if (t.getDirection() != RailDirection.OUT || !a.getAccountNumber().equals(r.accountNumber())
                || t.getAmount().compareTo(r.amount()) != 0 || !t.getRail().equalsIgnoreCase(r.rail())) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used for a different request");
        }
        return t;
    }

    // ------------------------------------------------------------------ progress

    public WithdrawalView get(Long userId, String publicId) {
        return view(owned(userId, publicId));
    }

    public List<WithdrawalView> recent(Long userId) {
        return transfers.findByUserIdAndDirectionOrderByIdDesc(userId, RailDirection.OUT, PageRequest.of(0, 20))
                .stream().map(this::view).toList();
    }

    /** Asks the rail for news on a withdrawal that is still processing. Safe to call any time. */
    public WithdrawalView refresh(Long userId, String publicId) {
        return view(refresh(owned(userId, publicId)));
    }

    RailTransfer refresh(RailTransfer t) {
        if (t.getStatus().isFinal() || t.getDirection() != RailDirection.OUT) {
            return t;
        }
        // No provider reference yet: the first request's answer was lost. Sending again with the same id is safe.
        if (t.getProviderReference() == null) {
            return send(t);
        }
        PaymentRailAdapter rail = rails.get(t.getRail());
        try {
            return record(t.getId(), rail.payoutStatus(t.getProviderReference(),
                    new Money(t.getAmount(), t.getCurrency()), t.getDestination()));
        } catch (ApiException e) {
            log.info("Could not refresh payout {}: {}", t.getPublicId(), e.getMessage());
            return transfers.findById(t.getId()).orElseThrow();
        }
    }

    /** A webhook said this payout changed: read its state from the rail. */
    void onProviderUpdate(RailTransfer t) {
        refresh(t);
    }

    /** Picks up payouts the rail is still deciding (PayPal: PENDING, UNCLAIMED) in case no webhook arrives. */
    @Scheduled(fixedDelayString = "${app.rails.payout-sweep-ms:60000}", initialDelay = 30000)
    public void sweep() {
        Instant cutoff = clock.instant().minus(Duration.ofSeconds(20));
        for (RailTransfer t : transfers.findTop20ByDirectionAndStatusOrderByIdAsc(RailDirection.OUT, RailTransferStatus.CREATED)) {
            if (t.getUpdatedAt().isAfter(cutoff)) {
                continue;
            }
            try {
                refresh(t);
            } catch (RuntimeException e) {
                log.warn("Payout sweep failed for {}: {}", t.getPublicId(), e.toString());
            }
        }
    }

    /** Sends to the rail (outside any transaction). An unclear outcome leaves the money held for a later retry. */
    private RailTransfer send(RailTransfer t) {
        PaymentRailAdapter rail = rails.get(t.getRail());
        PayoutResult result;
        try {
            result = rail.payOut(t.getPublicId(), new Money(t.getAmount(), t.getCurrency()), t.getDestination(),
                    "Withdrawal from your Virtual Bank account");
        } catch (ApiException e) {
            log.warn("Payout {} not confirmed by {}: {}; money stays held", t.getPublicId(), rail.code(), e.getMessage());
            return touch(t.getId(), "SENDING");
        }
        return record(t.getId(), result);
    }

    RailTransfer record(Long id, PayoutResult r) {
        return switch (r.status()) {
            case COMPLETED -> settle(id, r);
            case FAILED -> giveBack(id, r);
            case PENDING -> retrying(() -> tx.execute(s -> {
                RailTransfer t = transfers.findById(id).orElseThrow();
                if (t.getProviderReference() == null && r.providerReference() != null) {
                    t.setProviderReference(r.providerReference());
                }
                t.setProviderStatus(r.providerStatus());
                t.setUpdatedAt(clock.instant());
                return transfers.save(t);
            }));
        };
    }

    /** The rail paid: the held money becomes the rail's (it left our account there). */
    private RailTransfer settle(Long id, PayoutResult r) {
        return retrying(() -> tx.execute(s -> {
            RailTransfer t = transfers.findById(id).orElseThrow();
            if (t.getStatus() != RailTransferStatus.CREATED) {
                return t;
            }
            Account hold = accountService.systemAccount(HOLD, t.getCurrency());
            Account railAccount = accountService.systemAccount(t.getRail(), t.getCurrency());
            LedgerTransaction posted = ledger.post(new Posting(TransactionType.PAYOUT_SENT, hold, railAccount,
                    t.getAmount(), "Withdrawal sent", t.getUserId(), null));
            t.setStatus(RailTransferStatus.COMPLETED);
            t.setSettleTransactionId(posted.getId());
            if (t.getProviderReference() == null) t.setProviderReference(r.providerReference());
            t.setProviderStatus(r.providerStatus());
            t.setUpdatedAt(clock.instant());
            transfers.save(t);
            audit.record(t.getUserId(), "WITHDRAWAL_COMPLETED", t.getPublicId());
            events.publish("payout.completed", t.getPublicId(), payload(t));
            return t;
        }));
    }

    /** The rail will never pay it: the held money goes back to the customer. */
    private RailTransfer giveBack(Long id, PayoutResult r) {
        return retrying(() -> tx.execute(s -> {
            RailTransfer t = transfers.findById(id).orElseThrow();
            if (t.getStatus() != RailTransferStatus.CREATED) {
                return t;
            }
            Account hold = accountService.systemAccount(HOLD, t.getCurrency());
            Account customer = accounts.findById(t.getAccountId()).orElseThrow();
            LedgerTransaction posted = ledger.post(new Posting(TransactionType.PAYOUT_RETURNED, hold, customer,
                    t.getAmount(), "Withdrawal returned", t.getUserId(), null));
            t.setStatus(RailTransferStatus.FAILED);
            t.setSettleTransactionId(posted.getId());
            if (t.getProviderReference() == null) t.setProviderReference(r.providerReference());
            t.setProviderStatus(r.providerStatus());
            String reason = r.failureReason() == null ? "The payment could not be sent" : r.failureReason();
            t.setFailureReason(reason.length() <= 200 ? reason : reason.substring(0, 200));
            t.setUpdatedAt(clock.instant());
            transfers.save(t);
            audit.record(t.getUserId(), "WITHDRAWAL_RETURNED", t.getPublicId());
            events.publish("payout.failed", t.getPublicId(), payload(t));
            return t;
        }));
    }

    private RailTransfer touch(Long id, String providerStatus) {
        return retrying(() -> tx.execute(s -> {
            RailTransfer t = transfers.findById(id).orElseThrow();
            t.setProviderStatus(providerStatus);
            t.setUpdatedAt(clock.instant());
            return transfers.save(t);
        }));
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, Object> payload(RailTransfer t) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("railTransferId", t.getPublicId());
        p.put("rail", t.getRail());
        p.put("userId", t.getUserId());
        p.put("amount", t.getAmount());
        p.put("currency", t.getCurrency());
        p.put("status", t.getStatus().name());
        return p;
    }

    private static String destination(PaymentRailAdapter rail, String raw) {
        String d = raw == null ? "" : raw.trim();
        if (rail.payoutDestination() == PayoutDestination.EMAIL) {
            if (!EMAIL.matcher(d).matches() || d.length() > 200) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DESTINATION",
                        "Enter the email address of the " + rail.displayName() + " account");
            }
            return d.toLowerCase();
        }
        if (rail.payoutDestination() == com.vbank.rail.PaymentRailAdapter.PayoutDestination.PHONE) {
            return com.vbank.common.Msisdn.normalize(d).orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST,
                    "INVALID_DESTINATION", "Enter the " + rail.displayName() + " number, e.g. 0771234567"));
        }
        if (d.isEmpty() || d.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DESTINATION", "Say where the money should go");
        }
        return d;
    }

    private Account ownedActive(Long userId, String accountNumber) {
        Account a = accounts.findByAccountNumber(accountNumber)
                .filter(x -> x.getKind() == AccountKind.CUSTOMER && userId.equals(x.getUserId()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "You have no account with that number"));
        if (a.getStatus() != AccountStatus.ACTIVE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "ACCOUNT_NOT_ACTIVE", "This account cannot send money right now");
        }
        return a;
    }

    private RailTransfer owned(Long userId, String publicId) {
        return transfers.findByPublicIdAndUserId(publicId, userId)
                .filter(t -> t.getDirection() == RailDirection.OUT)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "WITHDRAWAL_NOT_FOUND", "No withdrawal with that id"));
    }

    private <T> T retrying(java.util.function.Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return work.get();
            } catch (OptimisticLockingFailureException | PessimisticLockingFailureException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw new ApiException(HttpStatus.CONFLICT, "CONCURRENT_UPDATE", "Busy. Please try again.");
                }
            }
        }
    }

    WithdrawalView view(RailTransfer t) {
        Account a = accounts.findById(t.getAccountId()).orElseThrow();
        PaymentRailAdapter rail = rails.all().stream().filter(x -> x.code().equals(t.getRail())).findFirst().orElse(null);
        String reference = t.getLedgerTransactionId() == null ? null
                : ledgerTransactions.findById(t.getLedgerTransactionId()).map(LedgerTransaction::getReference).orElse(null);
        return new WithdrawalView(t.getPublicId(), t.getRail(), rail == null ? t.getRail() : rail.displayName(),
                rail != null && rail.simulated(), t.getStatus(), t.getAmount().setScale(2, RoundingMode.HALF_UP),
                t.getCurrency(), a.getAccountNumber(), t.getDestination(), t.getProviderStatus(), reference,
                t.getFailureReason(), t.getCreatedAt());
    }
}
