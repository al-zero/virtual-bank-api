package com.vbank.rail;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.account.AccountRepository;
import com.vbank.common.ApiException;
import com.vbank.pin.PinService;
import com.vbank.rail.TopUpService.StartTopUp;
import com.vbank.rail.TopUpService.TopUpView;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Moving money from one rail to another in one step, e.g. PayPal in and EcoCash out. It runs through the
 * customer's account: a top-up from the source rail, then, once that money has arrived, a withdrawal to the
 * destination (see {@link TopUpService#continueMove}). The PIN is checked once, here, before anything moves.
 *
 * <p>Nothing goes out before the money is in: if the top-up fails, nothing was taken and nothing is sent. If the
 * onward leg cannot go (limits, the destination refusing it), the money stays in, or comes back to, the account.
 */
@Service
public class MoveService {
    private final TopUpService topUps;
    private final WithdrawalService withdrawals;
    private final RailTransferRepository transfers;
    private final AccountRepository accounts;
    private final PaymentRails rails;
    private final PinService pins;

    public MoveService(TopUpService topUps, WithdrawalService withdrawals, RailTransferRepository transfers,
                       AccountRepository accounts, PaymentRails rails, PinService pins) {
        this.topUps = topUps;
        this.withdrawals = withdrawals;
        this.transfers = transfers;
        this.accounts = accounts;
        this.rails = rails;
        this.pins = pins;
    }

    public record StartMove(String accountNumber, BigDecimal amount, String fromRail, String payer, String toRail,
                            String destination, String pin, TopUpClient client) {}

    /**
     * PAYING_IN: waiting for the source rail (approve there, or on the phone). SENDING: the money arrived and is
     * on its way to the destination. COMPLETED: delivered. KEPT: arrived but could not be sent on, so it is in the
     * account ({@code note} says why). FAILED: the source payment did not happen, nothing was taken.
     */
    public enum MoveStatus { PAYING_IN, SENDING, COMPLETED, KEPT, FAILED }

    public record MoveView(String id, MoveStatus status, BigDecimal amount, String currency, String accountNumber,
                           String fromRail, String fromName, String payer, String toRail, String toName,
                           String destination, String approvalUrl, String withdrawalId, String providerStatus,
                           String note, Instant createdAt) {}

    public MoveView start(Long userId, StartMove r, String idempotencyKey) {
        pins.verify(userId, r.pin());
        if (idempotencyKey != null) {
            Optional<RailTransfer> previous = transfers.findByUserIdAndIdempotencyKey(userId, idempotencyKey);
            if (previous.isPresent()) {
                RailTransfer t = previous.get();
                if (t.getOnwardRail() == null || !t.getOnwardRail().equalsIgnoreCase(r.toRail())) {
                    throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                            "This Idempotency-Key was already used for a different request");
                }
                // The top-up's own replay check compares account, amount and source rail.
            }
        }
        if (r.fromRail().equalsIgnoreCase(r.toRail())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SAME_RAIL", "Pick two different services to move between");
        }
        Account account = accounts.findByAccountNumber(r.accountNumber())
                .filter(a -> a.getKind() == AccountKind.CUSTOMER && userId.equals(a.getUserId()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "You have no account with that number"));
        // Check the onward leg first, so a move that could never be sent on does not take any money.
        String destination = withdrawals.checkOnward(account, r.toRail(), r.destination(), r.amount());
        TopUpView started = topUps.start(userId, new StartTopUp(r.accountNumber(), r.amount(), r.fromRail(), r.client(),
                r.payer(), r.toRail(), destination), idempotencyKey);
        return view(transfers.findByPublicId(started.id()).orElseThrow());
    }

    public MoveView get(Long userId, String id) {
        return view(owned(userId, id));
    }

    public List<MoveView> recent(Long userId) {
        return transfers.findByUserIdAndOnwardRailIsNotNullOrderByIdDesc(userId, PageRequest.of(0, 20)).stream()
                .map(this::view).toList();
    }

    /** Moves it along: checks the source payment, starts the onward leg, or asks the destination for news. */
    public MoveView refresh(Long userId, String id) {
        RailTransfer t = owned(userId, id);
        t = t.getStatus() == RailTransferStatus.CREATED ? topUps.captureAndComplete(t) : topUps.continueMove(t);
        if (t.getOnwardTransferId() != null) {
            transfers.findById(t.getOnwardTransferId()).ifPresent(withdrawals::refresh);
        }
        return view(transfers.findById(t.getId()).orElseThrow());
    }

    private RailTransfer owned(Long userId, String id) {
        return transfers.findByPublicIdAndUserId(id, userId)
                .filter(t -> t.getOnwardRail() != null)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MOVE_NOT_FOUND", "No move with that id"));
    }

    MoveView view(RailTransfer in) {
        RailTransfer out = in.getOnwardTransferId() == null ? null : transfers.findById(in.getOnwardTransferId()).orElse(null);
        MoveStatus status;
        String note = null;
        switch (in.getStatus()) {
            case CREATED -> status = MoveStatus.PAYING_IN;
            case COMPLETED -> {
                if (out == null) {
                    status = in.getOnwardNote() == null ? MoveStatus.SENDING : MoveStatus.KEPT;
                    note = in.getOnwardNote();
                } else {
                    status = switch (out.getStatus()) {
                        case CREATED -> MoveStatus.SENDING;
                        case COMPLETED -> MoveStatus.COMPLETED;
                        default -> MoveStatus.KEPT;
                    };
                    if (status == MoveStatus.KEPT) note = out.getFailureReason();
                }
            }
            default -> {
                status = MoveStatus.FAILED;
                note = in.getFailureReason();
            }
        }
        Account account = accounts.findById(in.getAccountId()).orElseThrow();
        return new MoveView(in.getPublicId(), status, in.getAmount().setScale(2, RoundingMode.HALF_UP), in.getCurrency(),
                account.getAccountNumber(), in.getRail(), rails.displayName(in.getRail()).orElse(in.getRail()),
                in.getDestination(), in.getOnwardRail(), rails.displayName(in.getOnwardRail()).orElse(in.getOnwardRail()),
                in.getOnwardDestination(), status == MoveStatus.PAYING_IN ? in.getApprovalUrl() : null,
                out == null ? null : out.getPublicId(), out == null ? null : out.getProviderStatus(), note,
                in.getCreatedAt());
    }
}
