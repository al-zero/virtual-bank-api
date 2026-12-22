package com.vbank.rail;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.account.AccountRepository;
import com.vbank.account.AccountService;
import com.vbank.account.AccountStatus;
import com.vbank.audit.AuditService;
import com.vbank.common.ApiException;
import com.vbank.common.Currencies;
import com.vbank.config.AppProperties;
import com.vbank.events.EventPublisher;
import com.vbank.ledger.LedgerService;
import com.vbank.ledger.LedgerService.Posting;
import com.vbank.ledger.LedgerTransaction;
import com.vbank.ledger.LedgerTransactionRepository;
import com.vbank.ledger.TransactionType;
import com.vbank.rail.PaymentRailAdapter.CaptureResult;
import com.vbank.rail.PaymentRailAdapter.Money;
import com.vbank.rail.PaymentRailAdapter.PayInSession;
import com.vbank.rail.PaymentRailAdapter.RailEvent;
import com.vbank.user.User;
import com.vbank.user.UserRepository;
import com.vbank.user.UserStatus;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Top-ups through a payment rail (pay-ins). The flow:
 * <ol>
 *   <li>{@link #start}: a CREATED rail_transfer, then the provider order, then the approval link for the user.</li>
 *   <li>The user approves at the provider, which sends them back to {@link #handleReturn}.</li>
 *   <li>{@link #captureAndComplete}: the provider takes the money, and only then is the ledger credited from the
 *       rail's system account.</li>
 * </ol>
 * Webhooks ({@link #handleWebhook}) drive the same steps when the user never comes back. Completion is idempotent:
 * whichever path arrives first credits the account, the others see COMPLETED and do nothing.
 *
 * <p>Provider calls never run inside a database transaction, so a slow provider cannot hold row locks.
 */
@Service
public class TopUpService {
    private static final Logger log = LoggerFactory.getLogger(TopUpService.class);
    private static final int MAX_ATTEMPTS = 5;

    private final RailTransferRepository transfers;
    private final ProviderEventRepository providerEvents;
    private final AccountRepository accounts;
    private final AccountService accountService;
    private final UserRepository users;
    private final LedgerService ledger;
    private final LedgerTransactionRepository ledgerTransactions;
    private final PaymentRails rails;
    private final AuditService audit;
    private final EventPublisher events;
    private final AppProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final WithdrawalService withdrawals;

    public TopUpService(RailTransferRepository transfers, ProviderEventRepository providerEvents,
                        AccountRepository accounts, AccountService accountService, UserRepository users,
                        LedgerService ledger, LedgerTransactionRepository ledgerTransactions, PaymentRails rails,
                        AuditService audit, EventPublisher events, AppProperties props, TransactionTemplate tx,
                        Clock clock, WithdrawalService withdrawals) {
        this.transfers = transfers;
        this.providerEvents = providerEvents;
        this.accounts = accounts;
        this.accountService = accountService;
        this.users = users;
        this.ledger = ledger;
        this.ledgerTransactions = ledgerTransactions;
        this.rails = rails;
        this.audit = audit;
        this.events = events;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
        this.withdrawals = withdrawals;
    }

    /**
     * {@code client} (may be null) decides where the provider sends the user back to. {@code payer} is the
     * customer's mobile number, needed by PHONE rails such as EcoCash (ignored by the others).
     */
    public record StartTopUp(String accountNumber, BigDecimal amount, String rail, TopUpClient client, String payer,
                             String onwardRail, String onwardDestination) {
        public StartTopUp(String accountNumber, BigDecimal amount, String rail, TopUpClient client) {
            this(accountNumber, amount, rail, client, null);
        }

        public StartTopUp(String accountNumber, BigDecimal amount, String rail, TopUpClient client, String payer) {
            this(accountNumber, amount, rail, client, payer, null, null);
        }
    }

    public record TopUpView(String id, String rail, String railName, boolean simulated, RailTransferStatus status,
                            BigDecimal amount, String currency, String accountNumber, String approvalUrl,
                            String reference, String failureReason, Instant createdAt, String onwardRail) {}

    // ------------------------------------------------------------------ start

    public TopUpView start(Long userId, StartTopUp r, String idempotencyKey) {
        if (idempotencyKey != null) {
            Optional<RailTransfer> previous = transfers.findByUserIdAndIdempotencyKey(userId, idempotencyKey);
            if (previous.isPresent()) {
                return replay(previous.get(), r);
            }
        }
        User user = users.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Unknown user"));
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_NOT_ACTIVATED", "Activate your profile first");
        }
        Account account = ownedActive(userId, r.accountNumber());
        PaymentRailAdapter rail = rails.forPayIn(r.rail(), account.getCurrency());
        BigDecimal amount = r.amount();
        Currencies.requirePrecision(amount, account.getCurrency());
        BigDecimal max = props.accounts().currencies().get(account.getCurrency()).perTransferMax();
        if (amount.compareTo(max) > 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TOPUP_LIMIT",
                    "The most you can add at once is " + Currencies.plain(max, account.getCurrency()) + " " + account.getCurrency(),
                    Map.of("max", max));
        }
        Optional<BigDecimal> min = rail.minimumPayIn(account.getCurrency());
        if (min.isPresent() && amount.compareTo(min.get()) < 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TOPUP_MINIMUM",
                    "The least you can add with " + rail.displayName() + " is " + min.get().toPlainString() + " "
                            + account.getCurrency(), Map.of("min", min.get()));
        }
        String payer = null;
        if (rail.payInMethod() == PaymentRailAdapter.PayInMethod.PHONE) {
            payer = com.vbank.common.Msisdn.normalize(r.payer()).orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST,
                    "INVALID_PAYER", "Enter the " + rail.displayName() + " number to pay from, e.g. 0771234567"));
        }
        String payerNumber = payer;

        RailTransfer created;
        try {
            created = tx.execute(s -> {
                Instant now = clock.instant();
                RailTransfer t = new RailTransfer();
                t.setPublicId(UUID.randomUUID().toString());
                t.setUserId(userId);
                t.setAccountId(account.getId());
                t.setRail(rail.code());
                t.setDirection(RailDirection.IN);
                t.setAmount(amount);
                t.setCurrency(account.getCurrency());
                t.setStatus(RailTransferStatus.CREATED);
                t.setIdempotencyKey(idempotencyKey);
                t.setDestination(payerNumber); // for a pay-in: the number paying
                t.setOnwardRail(r.onwardRail() == null ? null : r.onwardRail().toUpperCase());
                t.setOnwardDestination(r.onwardDestination());
                t.setCreatedAt(now);
                t.setUpdatedAt(now);
                return transfers.saveAndFlush(t);
            });
        } catch (DataIntegrityViolationException e) {
            // Two requests with the same Idempotency-Key raced; the other one created it.
            RailTransfer other = idempotencyKey == null ? null
                    : transfers.findByUserIdAndIdempotencyKey(userId, idempotencyKey).orElse(null);
            if (other == null) {
                throw e;
            }
            return replay(other, r);
        }

        // The provider sends the browser back to us; we capture, then forward to the app that started it.
        String base = (r.client() == TopUpClient.MOBILE ? props.clients().mobileApiBaseUrl() : props.publicBaseUrl())
                + "/api/v1/topups";
        String suffix = rail.code() + (r.client() == null ? "" : "/" + r.client().path());
        PayInSession session;
        try {
            session = rail.startPayIn(created.getPublicId(), new Money(amount, account.getCurrency()),
                    base + "/return/" + suffix, base + "/cancel/" + suffix, payerNumber);
        } catch (RuntimeException e) {
            markFailed(created.getId(), "Could not start with " + rail.displayName());
            throw e;
        }
        RailTransfer saved = tx.execute(s -> {
            RailTransfer t = transfers.findById(created.getId()).orElseThrow();
            t.setProviderReference(session.providerReference());
            t.setApprovalUrl(session.approvalUrl());
            t.setUpdatedAt(clock.instant());
            return transfers.save(t);
        });
        audit.record(userId, "TOPUP_STARTED", saved.getPublicId());
        // Phone rails have no approval page: the customer approves on their phone, so check straight away
        // (the sandbox answers at once; for real payments this is usually still pending).
        if (saved.getApprovalUrl() == null) {
            return view(captureAndComplete(saved));
        }
        return view(saved);
    }

    private TopUpView replay(RailTransfer t, StartTopUp r) {
        Account a = accounts.findById(t.getAccountId()).orElseThrow();
        if (!a.getAccountNumber().equals(r.accountNumber()) || t.getAmount().compareTo(r.amount()) != 0
                || !t.getRail().equalsIgnoreCase(r.rail())) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used for a different top-up");
        }
        return view(t);
    }

    // ------------------------------------------------------------------ finish

    public TopUpView get(Long userId, String publicId) {
        return view(owned(userId, publicId));
    }

    public List<TopUpView> recent(Long userId) {
        return transfers.findByUserIdOrderByIdDesc(userId, PageRequest.of(0, 20)).stream().map(this::view).toList();
    }

    /** The app asks to finish a top-up after the user approved it (or to check on it). */
    public TopUpView capture(Long userId, String publicId) {
        RailTransfer t = owned(userId, publicId);
        return view(captureAndComplete(t));
    }

    /** The provider sent the user back after approving. Public: the provider's order id is the only key. */
    public TopUpView handleReturn(String railCode, String providerReference) {
        RailTransfer t = byProviderReference(railCode, providerReference);
        return view(captureAndComplete(t));
    }

    /** The user backed out at the provider. Nothing was taken, so the attempt just closes. */
    public TopUpView handleCancel(String railCode, String providerReference) {
        RailTransfer t = byProviderReference(railCode, providerReference);
        RailTransfer after = retrying(() -> tx.execute(s -> {
            RailTransfer fresh = transfers.findById(t.getId()).orElseThrow();
            if (fresh.getStatus() == RailTransferStatus.CREATED) {
                fresh.setStatus(RailTransferStatus.CANCELLED);
                fresh.setUpdatedAt(clock.instant());
                transfers.save(fresh);
            }
            return fresh;
        }));
        return view(after);
    }

    /** Captures with the provider (outside any DB transaction), then records the outcome. */
    RailTransfer captureAndComplete(RailTransfer t) {
        if (t.getStatus().isFinal() || t.getProviderReference() == null) {
            return continueMove(t);
        }
        PaymentRailAdapter rail = rails.get(t.getRail());
        CaptureResult result = rail.capturePayIn(t.getProviderReference(), new Money(t.getAmount(), t.getCurrency()),
                t.getDestination());
        return switch (result.status()) {
            case COMPLETED -> continueMove(complete(t.getId(), result.captureId(), result.captured()));
            case FAILED -> markFailed(t.getId(), result.failureReason());
            case PENDING -> transfers.findById(t.getId()).orElseThrow();
        };
    }

    /**
     * Credits the account for a capture the provider confirmed. Runs once per rail transfer no matter how many
     * paths (return, app, webhook) report the same capture.
     */
    RailTransfer complete(Long railTransferId, String captureId, Money captured) {
        return retrying(() -> tx.execute(s -> {
            RailTransfer t = transfers.findById(railTransferId).orElseThrow();
            if (t.getStatus() == RailTransferStatus.COMPLETED) {
                return t;
            }
            if (t.getStatus() != RailTransferStatus.CREATED) {
                // The provider took the money after we gave up on it: crediting is still right.
                log.warn("Capture {} arrived for rail transfer {} in status {}; crediting anyway",
                        captureId, t.getPublicId(), t.getStatus());
            }
            if (captured == null || captured.amount().compareTo(t.getAmount()) != 0
                    || !captured.currency().equals(t.getCurrency())) {
                // Never credit a different amount than the user agreed to. Needs a person to look at it.
                log.error("Rail transfer {} captured {} but expected {} {}; not crediting, needs review",
                        t.getPublicId(), captured, t.getAmount(), t.getCurrency());
                t.setStatus(RailTransferStatus.FAILED);
                t.setProviderCaptureId(captureId);
                t.setFailureReason("Captured amount differs; under review");
                t.setUpdatedAt(clock.instant());
                return transfers.save(t);
            }
            Account account = accounts.findById(t.getAccountId()).orElseThrow();
            Account railAccount = accountService.systemAccount(t.getRail(), t.getCurrency());
            PaymentRailAdapter rail = rails.get(t.getRail());
            LedgerTransaction posted = ledger.post(new Posting(TransactionType.PAYIN, railAccount, account,
                    t.getAmount(), "Top up via " + rail.displayName(), t.getUserId(), null));
            t.setStatus(RailTransferStatus.COMPLETED);
            t.setProviderCaptureId(captureId);
            t.setLedgerTransactionId(posted.getId());
            t.setFailureReason(null);
            t.setUpdatedAt(clock.instant());
            transfers.save(t);

            audit.record(t.getUserId(), "TOPUP_COMPLETED", posted.getReference());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("reference", posted.getReference());
            payload.put("railTransferId", t.getPublicId());
            payload.put("rail", t.getRail());
            payload.put("userId", t.getUserId());
            payload.put("amount", t.getAmount());
            payload.put("currency", t.getCurrency());
            events.publish("payin.completed", posted.getReference(), payload);
            return t;
        }));
    }

    // ------------------------------------------------------------------ moves

    /**
     * When a move's money has arrived, sends it on to the destination rail (outside any transaction). If that
     * cannot start, the note says why and the money stays in the account. Safe to call any number of times.
     */
    RailTransfer continueMove(RailTransfer t) {
        if (t.getStatus() != RailTransferStatus.COMPLETED || t.getOnwardRail() == null
                || t.getOnwardTransferId() != null || t.getOnwardNote() != null) {
            return t;
        }
        try {
            withdrawals.startOnward(t);
        } catch (ApiException e) {
            log.info("Move {} kept in the account: {}", t.getPublicId(), e.getMessage());
            retrying(() -> tx.execute(s -> {
                RailTransfer fresh = transfers.findById(t.getId()).orElseThrow();
                if (fresh.getOnwardTransferId() == null && fresh.getOnwardNote() == null) {
                    fresh.setOnwardNote(truncate(e.getMessage(), 200));
                    fresh.setUpdatedAt(clock.instant());
                    transfers.save(fresh);
                }
                return fresh;
            }));
        } catch (RuntimeException e) {
            // Something unexpected: the sweep tries again.
            log.warn("Move {} could not continue yet: {}", t.getPublicId(), e.toString());
        }
        return transfers.findById(t.getId()).orElseThrow();
    }

    /** Moves whose money arrived while the onward leg could not start (e.g. a crash in between). */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${app.rails.payout-sweep-ms:60000}",
            initialDelay = 40000)
    public void sweepMoves() {
        Instant cutoff = clock.instant().minusSeconds(20);
        for (RailTransfer t : transfers
                .findTop20ByStatusAndOnwardRailIsNotNullAndOnwardTransferIdIsNullAndOnwardNoteIsNullOrderByIdAsc(
                        RailTransferStatus.COMPLETED)) {
            if (t.getUpdatedAt().isBefore(cutoff)) {
                continueMove(t);
            }
        }
    }

    RailTransfer markFailed(Long railTransferId, String reason) {
        return retrying(() -> tx.execute(s -> {
            RailTransfer t = transfers.findById(railTransferId).orElseThrow();
            if (t.getStatus() == RailTransferStatus.CREATED) {
                t.setStatus(RailTransferStatus.FAILED);
                t.setFailureReason(reason == null ? "Failed" : truncate(reason, 200));
                t.setUpdatedAt(clock.instant());
                transfers.save(t);
            }
            return t;
        }));
    }

    // ------------------------------------------------------------------ webhooks

    /**
     * A webhook from {@code railCode}. Verified first; then stored once per event id, so a redelivered event
     * that was already processed does nothing. If processing fails the event stays unprocessed and the
     * provider's retry runs it again.
     */
    public void handleWebhook(String railCode, Map<String, String> headers, String rawBody) {
        PaymentRailAdapter rail = rails.get(railCode);
        Optional<RailEvent> maybe = rail.verifyWebhook(headers, rawBody);
        if (maybe.isEmpty()) {
            return;
        }
        RailEvent e = maybe.get();
        Long eventRowId;
        try {
            eventRowId = tx.execute(s -> {
                Optional<ProviderEvent> existing = providerEvents.findByProviderAndEventId(rail.code(), e.eventId());
                if (existing.isPresent()) {
                    return existing.get().getProcessedAt() == null ? existing.get().getId() : null;
                }
                ProviderEvent row = new ProviderEvent();
                row.setProvider(rail.code());
                row.setEventId(e.eventId());
                row.setEventType(e.eventType());
                row.setPayload(rawBody);
                row.setReceivedAt(clock.instant());
                return providerEvents.saveAndFlush(row).getId();
            });
        } catch (DataIntegrityViolationException dup) {
            return; // The same event is being handled by a parallel delivery.
        }
        if (eventRowId == null) {
            log.info("Ignoring duplicate {} event {}", rail.code(), e.eventId());
            return;
        }

        Optional<RailTransfer> target = e.providerReference() == null ? Optional.empty()
                : transfers.findByRailAndProviderReference(rail.code(), e.providerReference());
        if (target.isEmpty()) {
            log.warn("{} event {} ({}) is for unknown reference {}", rail.code(), e.eventId(), e.eventType(),
                    e.providerReference());
        } else {
            RailTransfer t = target.get();
            switch (e.kind()) {
                case PAYIN_APPROVED -> captureAndComplete(t);
                case PAYIN_COMPLETED -> continueMove(complete(t.getId(), e.captureId(), e.amount()));
                case PAYIN_FAILED -> markFailed(t.getId(), "Payment " + e.eventType().toLowerCase());
                case PAYOUT_UPDATED -> withdrawals.onProviderUpdate(t);
            }
        }
        tx.executeWithoutResult(s -> providerEvents.findById(eventRowId).ifPresent(row -> {
            row.setProcessedAt(clock.instant());
            providerEvents.save(row);
        }));
    }

    // ------------------------------------------------------------------ helpers

    private Account ownedActive(Long userId, String accountNumber) {
        Account a = accounts.findByAccountNumber(accountNumber)
                .filter(x -> x.getKind() == AccountKind.CUSTOMER && userId.equals(x.getUserId()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "You have no account with that number"));
        if (a.getStatus() != AccountStatus.ACTIVE) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "ACCOUNT_NOT_ACTIVE", "This account cannot receive money right now");
        }
        return a;
    }

    private RailTransfer owned(Long userId, String publicId) {
        return transfers.findByPublicIdAndUserId(publicId, userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TOPUP_NOT_FOUND", "No top-up with that id"));
    }

    private RailTransfer byProviderReference(String railCode, String providerReference) {
        String code = railCode == null ? "" : railCode.toUpperCase();
        return transfers.findByRailAndProviderReference(code, providerReference)
                // Stripe sends the user back with our own id (an unguessable UUID) instead of its session id.
                .or(() -> transfers.findByPublicId(providerReference).filter(t -> t.getRail().equals(code)))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TOPUP_NOT_FOUND", "No top-up with that reference"));
    }

    /** Re-runs on optimistic or lock conflicts (another path finishing the same top-up, or a busy account). */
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

    TopUpView view(RailTransfer t) {
        Account a = accounts.findById(t.getAccountId()).orElseThrow();
        PaymentRailAdapter rail = rails.all().stream().filter(r -> r.code().equals(t.getRail())).findFirst().orElse(null);
        String reference = t.getLedgerTransactionId() == null ? null
                : ledgerTransactions.findById(t.getLedgerTransactionId()).map(LedgerTransaction::getReference).orElse(null);
        return new TopUpView(t.getPublicId(), t.getRail(), rail == null ? t.getRail() : rail.displayName(),
                rail != null && rail.simulated(), t.getStatus(), t.getAmount().setScale(2, java.math.RoundingMode.HALF_UP),
                t.getCurrency(), a.getAccountNumber(),
                t.getStatus() == RailTransferStatus.CREATED ? t.getApprovalUrl() : null, reference,
                t.getFailureReason(), t.getCreatedAt(), t.getOnwardRail());
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
