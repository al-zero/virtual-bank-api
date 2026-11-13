package com.vbank.ledger;

import com.vbank.account.Account;
import com.vbank.account.AccountKind;
import com.vbank.common.ApiException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only code that moves money. Every posting writes one debit and one credit entry that sum to zero
 * and updates the cached balance on both accounts. The accounts' @Version columns make a concurrent posting
 * on the same account fail with an optimistic-lock error instead of silently overwriting a balance;
 * callers retry the whole transaction.
 */
@Service
public class LedgerService {
    private final LedgerTransactionRepository transactions;
    private final LedgerEntryRepository entries;
    private final Clock clock;

    public LedgerService(LedgerTransactionRepository transactions, LedgerEntryRepository entries, Clock clock) {
        this.transactions = transactions;
        this.entries = entries;
        this.clock = clock;
    }

    /**
     * @param source      account the money leaves; a CUSTOMER source must have enough balance
     * @param destination account the money arrives in
     */
    public record Posting(TransactionType type, Account source, Account destination, BigDecimal amount,
                          String description, Long initiatedBy, String idempotencyKey) {}

    /** Both accounts must be managed entities loaded in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerTransaction post(Posting p) {
        Account src = p.source();
        Account dst = p.destination();
        if (p.amount() == null || p.amount().signum() <= 0 || p.amount().scale() > 4) {
            throw new IllegalArgumentException("Amount must be positive with at most 4 decimals: " + p.amount());
        }
        if (src.getId().equals(dst.getId())) {
            throw new IllegalArgumentException("Source and destination are the same account");
        }
        if (!src.getCurrency().equals(dst.getCurrency())) {
            throw new IllegalArgumentException("Currency mismatch: " + src.getCurrency() + " -> " + dst.getCurrency());
        }
        if (src.getKind() == AccountKind.CUSTOMER && src.getBalance().compareTo(p.amount()) < 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_FUNDS",
                    "Not enough money in the account", Map.of("available", src.getBalance()));
        }

        Instant now = clock.instant();
        LedgerTransaction tx = new LedgerTransaction();
        tx.setReference(References.generate(now));
        tx.setType(p.type());
        tx.setCurrency(src.getCurrency());
        tx.setAmount(p.amount());
        tx.setSourceAccountId(src.getId());
        tx.setDestinationAccountId(dst.getId());
        tx.setDescription(p.description());
        tx.setInitiatedBy(p.initiatedBy());
        tx.setIdempotencyKey(p.idempotencyKey());
        tx.setCreatedAt(now);
        tx = transactions.save(tx);

        apply(tx, src, p.amount().negate(), now);
        apply(tx, dst, p.amount(), now);
        return tx;
    }

    private void apply(LedgerTransaction tx, Account account, BigDecimal delta, Instant now) {
        BigDecimal after = account.getBalance().add(delta);
        account.setBalance(after);
        LedgerEntry e = new LedgerEntry();
        e.setTransactionId(tx.getId());
        e.setAccountId(account.getId());
        e.setAmount(delta);
        e.setBalanceAfter(after);
        e.setCreatedAt(now);
        entries.save(e);
    }

    /** Balance recomputed from the ledger. Equal to the cached balance unless something bypassed this service. */
    @Transactional(readOnly = true)
    public BigDecimal derivedBalance(Long accountId) {
        return entries.sumForAccount(accountId);
    }
}
