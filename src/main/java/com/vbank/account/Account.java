package com.vbank.account;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "accounts")
@Getter
@Setter
@NoArgsConstructor
public class Account {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Null for SYSTEM accounts. */
    private Long userId;
    private String accountNumber;
    private String currency;

    @Enumerated(EnumType.STRING)
    private AccountKind kind = AccountKind.CUSTOMER;

    /** Set only on SYSTEM accounts, e.g. FUNDING. */
    private String systemCode;

    @Enumerated(EnumType.STRING)
    private AccountStatus status = AccountStatus.PENDING;

    /** Cache of the sum of this account's ledger entries; only LedgerService changes it. */
    @Column(precision = 19, scale = 4)
    private BigDecimal balance = BigDecimal.ZERO;

    /** Bumped on every balance change, so two concurrent postings cannot overwrite each other. */
    @Version
    private long version;

    private Instant createdAt;
}
