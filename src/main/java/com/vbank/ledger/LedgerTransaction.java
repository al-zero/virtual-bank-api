package com.vbank.ledger;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Header of one money movement. Its two ledger entries carry the actual debit and credit. Never updated. */
@Entity
@Table(name = "ledger_transactions")
@Getter
@Setter
@NoArgsConstructor
public class LedgerTransaction {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String reference;

    @Enumerated(EnumType.STRING)
    private TransactionType type;

    private String currency;

    @Column(precision = 19, scale = 4)
    private BigDecimal amount;

    private Long sourceAccountId;
    private Long destinationAccountId;
    private String description;
    private Long initiatedBy;
    private String idempotencyKey;
    private Instant createdAt;
}
