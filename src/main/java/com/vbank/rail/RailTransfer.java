package com.vbank.rail;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** One pay-in or payout attempt with an external rail. See V3__rails.sql. */
@Entity
@Table(name = "rail_transfers")
@Getter
@Setter
@NoArgsConstructor
public class RailTransfer {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Random id shown to clients, so internal ids are not guessable. */
    private String publicId;
    private Long userId;
    private Long accountId;
    private String rail;

    @Enumerated(EnumType.STRING)
    private RailDirection direction;

    @Column(precision = 19, scale = 4)
    private BigDecimal amount;
    private String currency;

    @Enumerated(EnumType.STRING)
    private RailTransferStatus status;

    private String idempotencyKey;
    private String providerReference;
    private String providerCaptureId;
    private String approvalUrl;
    private String failureReason;
    private Long ledgerTransactionId;

    /** Withdrawals: where the money goes, e.g. a PayPal email. */
    private String destination;

    /** The provider's own status word when it says more than ours, e.g. UNCLAIMED. */
    private String providerStatus;

    /** Withdrawals: the second posting, PAYOUT_SENT or PAYOUT_RETURNED. */
    private Long settleTransactionId;

    /** Moves: a top-up that is sent on to another rail once it arrives (see V5__moves.sql). */
    private String onwardRail;
    private String onwardDestination;
    /** The onward withdrawal, once started. */
    private Long onwardTransferId;
    /** Why the onward leg did not start; the money then stays in the account. */
    private String onwardNote;

    /** Lets the webhook and the user's own capture race safely: the loser retries and sees COMPLETED. */
    @Version
    private long version;

    private Instant createdAt;
    private Instant updatedAt;
}
