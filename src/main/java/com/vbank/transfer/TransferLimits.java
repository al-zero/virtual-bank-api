package com.vbank.transfer;

import com.vbank.config.AppProperties;
import com.vbank.config.AppProperties.CurrencyLimits;
import com.vbank.ledger.LedgerTransactionRepository;
import com.vbank.ledger.TransactionType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.springframework.stereotype.Component;

/** Per-transfer and per-day caps from app.accounts.currencies. The day runs midnight to midnight UTC. */
@Component
public class TransferLimits {
    private final AppProperties props;
    private final LedgerTransactionRepository transactions;
    private final Clock clock;

    public TransferLimits(AppProperties props, LedgerTransactionRepository transactions, Clock clock) {
        this.props = props;
        this.transactions = transactions;
        this.clock = clock;
    }

    public record Usage(BigDecimal perTransferMax, BigDecimal dailyMax, BigDecimal usedToday) {
        public BigDecimal remainingToday() {
            return dailyMax.subtract(usedToday).max(BigDecimal.ZERO);
        }
    }

    public Usage usage(Long accountId, String currency) {
        CurrencyLimits l = props.accounts().currencies().get(currency);
        Instant midnight = LocalDate.now(clock.withZone(ZoneOffset.UTC)).atStartOfDay(ZoneOffset.UTC).toInstant();
        // Transfers and withdrawals share the daily limit; a withdrawal that came back no longer counts.
        BigDecimal used = transactions.sumOutgoingSince(accountId, TransactionType.TRANSFER, midnight)
                .add(transactions.sumOutgoingSince(accountId, TransactionType.PAYOUT, midnight))
                .subtract(transactions.sumIncomingSince(accountId, TransactionType.PAYOUT_RETURNED, midnight))
                .max(BigDecimal.ZERO);
        // Config values arrive via YAML as doubles (1000.0); show them as money.
        return new Usage(l.perTransferMax().setScale(2, RoundingMode.HALF_UP), l.dailyMax().setScale(2, RoundingMode.HALF_UP),
                used.setScale(2, RoundingMode.HALF_UP));
    }
}
