package com.vbank.fx;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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

/** A conversion rate offered to one user for a short time, and the conversion once used. See V7__fx.sql. */
@Entity
@Table(name = "fx_quotes")
@Getter
@Setter
@NoArgsConstructor
public class FxQuote {
    public static final String QUOTED = "QUOTED";
    public static final String COMPLETED = "COMPLETED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String publicId;
    private Long userId;
    private Long fromAccountId;
    private Long toAccountId;
    private String fromCurrency;
    private String toCurrency;

    @Column(precision = 19, scale = 4)
    private BigDecimal sellAmount;
    @Column(precision = 19, scale = 4)
    private BigDecimal buyAmount;
    @Column(precision = 19, scale = 8)
    private BigDecimal rate;
    @Column(precision = 19, scale = 8)
    private BigDecimal marketRate;
    private String rateSource;

    private String status;
    private Long sellTransactionId;
    private Long buyTransactionId;

    private Instant expiresAt;
    private Instant completedAt;
    private Instant createdAt;

    /** Two confirmations of one quote race safely: the loser retries and sees COMPLETED. */
    @Version
    private long version;
}
